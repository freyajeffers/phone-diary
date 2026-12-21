# Streaming SHA-256 helpers, sourced by the backup and restore scripts.
#
# A backup artifact is the whole diary in one file, so every read of it has to be
# bounded. `sha256sum <artifact>` is bounded, but the moment the bytes are also
# needed (decrypting them, restoring them) the obvious spellings stop being so:
#
#   * reading the file into a shell variable (`$(cat "$artifact")`), or into a
#     second copy on disk, is a full copy of the diary in memory or in /tmp;
#   * verifying first and then decrypting re-reads the artifact, leaving a
#     window in which the file can change between the check and the use, and a
#     digest checked only afterwards accepts whatever was restored before it
#     notices.
#
# `stream_sha256` is the bounded digest pass. `stream_verified` is the
# single-read pass: the artifact is read exactly once, the bytes go through a
# `tee` to the consumer while a parallel `sha256sum` hashes the same bytes, and
# the digest is compared before the caller is allowed to believe the consumer
# saw a complete, intact artifact. A truncated read (a disk error, a short
# artifact) is caught too: the hasher sees fewer bytes and the digest differs.
#
# Memory is flat regardless of artifact size: `tee` and `sha256sum` move fixed
# buffers, and nothing here holds more than one chunk.

# The exit code for a conclusive digest mismatch (EX_DATAERR). Callers document
# it, because a timer-driven drill's failure is read by a machine before it is
# read by a person.
STREAM_MISMATCH=65

# stream_sha256 <file>
# Prints the file's SHA-256, reading it in bounded chunks.
stream_sha256() {
  sha256sum -- "$1" | cut -d' ' -f1
}

# Outputs of the last stream_verified call, for the caller's diagnostics:
#   STREAM_ACTUAL_DIGEST    the digest of the bytes that were read
#   STREAM_CONSUMER_STATUS the consumer's own exit status (0 when it succeeded)
STREAM_ACTUAL_DIGEST=""
STREAM_CONSUMER_STATUS=0

# stream_verified <file> <expected-sha256> [consumer...]
#
# Writes the file's bytes to stdout, or into the consumer command, and returns:
#   0                 the streamed digest equals <expected-sha256> and the
#                     consumer succeeded
#   STREAM_MISMATCH   the whole file was consumed, and its digest differs from
#                     <expected-sha256>: the artifact is corrupt or truncated
#   <other non-zero>  the consumer failed. STREAM_ACTUAL_DIGEST says whether the
#                     read was also short or different; when the consumer dies
#                     early the stream is cut short, so the digest alone is not
#                     proof of corruption and the consumer's failure is the
#                     honest diagnosis.
stream_verified() {
  local file="$1" expected="$2"
  shift 2
  local digest="" stream_rc=0
  local hasher_in hasher_out

  STREAM_ACTUAL_DIGEST=""
  STREAM_CONSUMER_STATUS=0

  # The hasher runs beside the stream, not in it: its stdin is a descriptor the
  # tee below writes into, so the consumer's exit status is the only one the
  # pipeline reports and the digest is read afterwards.
  coproc HASHER { sha256sum | cut -d' ' -f1; }
  # The coproc's descriptors are copied into ordinary named descriptors first:
  # referenced straight from the HASHER array inside a process substitution that
  # sits in a pipeline, bash resolves them to a closed descriptor ("Bad file
  # descriptor") even though the pipe is open.
  exec {hasher_in}<&"${HASHER[1]}"
  exec {HASHER[1]}>&-
  hasher_out="${HASHER[0]}"

  if (($#)); then
    tee >(cat >&"$hasher_in") <"$file" | "$@" || stream_rc=$?
  else
    tee >(cat >&"$hasher_in") <"$file" || stream_rc=$?
  fi

  # Close the write end so the hasher sees EOF, then collect its answer.
  exec {hasher_in}>&-
  read -r digest <&"$hasher_out" || true
  exec {hasher_out}<&-

  STREAM_ACTUAL_DIGEST="$digest"
  STREAM_CONSUMER_STATUS="$stream_rc"

  if [[ "$digest" == "$expected" ]]; then
    return "$stream_rc"
  fi
  if [[ "$stream_rc" -eq 0 ]]; then
    # Everything was read and the consumer accepted it, so the digest is
    # conclusive: the bytes on disk are not the bytes that were recorded.
    return "$STREAM_MISMATCH"
  fi
  return "$stream_rc"
}
