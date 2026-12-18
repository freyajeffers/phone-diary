#!/usr/bin/env bash
# Fail when two migration files share a version.
#
# Why this exists: Supabase records migrations in schema_migrations with version
# as the primary key. Two files with the same timestamp make `supabase db push` and
# a fresh database fail with duplicate key on the second file, while a portable
# harness that applies files by glob can still pass. A migration chain must be
# unique by construction.
#
#   tools/check-migration-versions.sh [migrations-dir]
#
# Exit 0: every version is unique.
# Exit 1: one or more versions are shared (names are printed).
# Exit 2: the directory is unusable (fails closed).
set -euo pipefail

dir=${1:-supabase/migrations}

if [[ ! -d "$dir" ]]; then
  echo "error: migration directory not found: $dir" >&2
  exit 2
fi

shopt -s nullglob
files=("$dir"/*.sql)
if (( ${#files[@]} == 0 )); then
  echo "error: no migration files in $dir" >&2
  exit 2
fi

versions=()
for file in "${files[@]}"; do
  name=${file##*/}
  version=${name%%_*}
  if [[ ! "$version" =~ ^[0-9]{14}$ ]]; then
    echo "error: migration filename has no 14-digit timestamp: $name" >&2
    exit 2
  fi
  versions+=("$version")
done

mapfile -t dups < <(printf '%s\n' "${versions[@]}" | sort | uniq -d)
if (( ${#dups[@]} > 0 )); then
  echo "error: duplicate migration version(s): ${dups[*]}" >&2
  for version in "${dups[@]}"; do
    echo "  $version:" >&2
    for file in "${files[@]}"; do
      name=${file##*/}
      if [[ "${name%%_*}" == "$version" ]]; then
        echo "    $name" >&2
      fi
    done
  done
  exit 1
fi

echo "ok: ${#files[@]} migration files, all versions unique"
