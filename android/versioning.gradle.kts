import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/*
 * Phone Diary versionCode = YYYYMMDDNN.
 *
 * NN is allocated once per packaging invocation. Local builds use a locked state
 * file outside the repository; CI can use the same persistent state file or an
 * explicit override. Explicit properties are available for reproducible builds
 * and release recovery.
 */
private val COUNTER_MIN = 1
private val COUNTER_MAX = 99
private val DATE_FORMAT = DateTimeFormatter.BASIC_ISO_DATE

private fun configuredValue(propertyName: String, environmentName: String): String? =
    providers.gradleProperty(propertyName).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(environmentName)?.trim()?.takeIf { it.isNotEmpty() }

private fun parseDateCode(raw: String): String {
    require(raw.matches(Regex("\\d{8}"))) {
        "PD_BUILD_DATE must use YYYYMMDD (got '$raw')"
    }
    return try {
        LocalDate.parse(raw, DATE_FORMAT).format(DATE_FORMAT)
    } catch (error: DateTimeParseException) {
        throw GradleException("PD_BUILD_DATE is not a calendar date: $raw", error)
    }
}

private fun parseCounter(raw: String, source: String): Int {
    val value = raw.toIntOrNull()
        ?: throw GradleException("$source must be an integer from $COUNTER_MIN to $COUNTER_MAX")
    require(value in COUNTER_MIN..COUNTER_MAX) {
        "$source must be from $COUNTER_MIN to $COUNTER_MAX (got $value)"
    }
    return value
}

private data class CounterState(
    val dateCode: String,
    val lastBuildNumber: Int,
)

private fun readCounterState(path: Path): CounterState? {
    if (!Files.isRegularFile(path)) return null
    val values =
        Files.readAllLines(path, StandardCharsets.UTF_8)
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }.toMap()
    val dateCode = values["date"] ?: return null
    val last = values["last"]?.toIntOrNull() ?: return null
    if (!dateCode.matches(Regex("\\d{8}")) || last !in COUNTER_MIN..COUNTER_MAX) return null
    return CounterState(dateCode, last)
}

private fun writeCounterState(path: Path, state: CounterState) {
    val parent = path.parent ?: Paths.get(".")
    Files.createDirectories(parent)
    val temporary = Files.createTempFile(parent, ".${path.fileName}.", ".tmp")
    try {
        Files.writeString(
            temporary,
            "date=${state.dateCode}\nlast=${state.lastBuildNumber}\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        runCatching {
            Files.setPosixFilePermissions(
                temporary,
                PosixFilePermissions.fromString("rw-------"),
            )
        }
        try {
            Files.move(
                temporary,
                path,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
        runCatching {
            Files.setPosixFilePermissions(
                path,
                PosixFilePermissions.fromString("rw-------"),
            )
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}

private fun resolveLocalCounter(path: Path, dateCode: String, allocate: Boolean): Int {
    val parent = path.parent ?: Paths.get(".")
    Files.createDirectories(parent)
    val lockPath = parent.resolve(".${path.fileName}.lock")
    val channel = FileChannel.open(
        lockPath,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
    )
    runCatching {
        Files.setPosixFilePermissions(
            lockPath,
            PosixFilePermissions.fromString("rw-------"),
        )
    }
    return channel.use { channel ->
        channel.lock().use {
            val previous = readCounterState(path)
            val next =
                when {
                    !allocate -> if (previous?.dateCode == dateCode) previous.lastBuildNumber else COUNTER_MIN
                    previous?.dateCode == dateCode -> previous.lastBuildNumber + 1
                    else -> COUNTER_MIN
                }
            require(next in COUNTER_MIN..COUNTER_MAX) {
                "No build numbers remain for $dateCode; set PD_BUILD_NUMBER explicitly or advance the date"
            }
            if (allocate) writeCounterState(path, CounterState(dateCode, next))
            next
        }
    }
}

private fun isPackagingInvocation(): Boolean =
    gradle.startParameter.taskNames.any { task ->
        when (task.substringAfterLast(':').lowercase()) {
            "assemble", "bundle", "package", "install" -> true
            else -> task.substringAfterLast(':').lowercase().startsWith("assemble") ||
                task.substringAfterLast(':').lowercase().startsWith("bundle") ||
                task.substringAfterLast(':').lowercase().startsWith("package") ||
                task.substringAfterLast(':').lowercase().startsWith("install")
        }
    }

val explicitVersionCode = configuredValue("pdVersionCode", "PD_VERSION_CODE")
val explicitBuildNumber = configuredValue("pdBuildNumber", "PD_BUILD_NUMBER")
val dateCode =
    parseDateCode(
        configuredValue("pdBuildDate", "PD_BUILD_DATE")
            ?: LocalDate.now(ZoneId.of(System.getenv("PD_BUILD_TIMEZONE") ?: "America/Los_Angeles"))
                .format(DATE_FORMAT),
    )
// The counter is shared mutable state, so its default path must not depend on the
// ambient environment. An interactive shell and a systemd service can export
// different XDG_STATE_HOME values and then keep two independent counters for the
// same day; the lower one can hand out a versionCode that was already published.
// The path is fixed and documented, and CI or an alternate host selects its own
// file with PD_BUILD_STATE_FILE (-PpdBuildStateFile).
val stateFile =
    Paths.get(
        configuredValue("pdBuildStateFile", "PD_BUILD_STATE_FILE")
            ?: "${System.getProperty("user.home")}/.config/phone-diary/build-counter.properties",
    )
val allocateOverride = configuredValue("pdAllocateBuild", "PD_ALLOCATE_BUILD")?.equals("true", ignoreCase = true)
var resolvedVersionCode: Int
var resolvedBuildNumber: Int?
if (explicitVersionCode != null) {
    resolvedVersionCode =
        explicitVersionCode.toLongOrNull()?.let { value ->
            require(value in 1..Int.MAX_VALUE) {
                "PD_VERSION_CODE must be from 1 to ${Int.MAX_VALUE} (got $value)"
            }
            value.toInt()
        } ?: throw GradleException("PD_VERSION_CODE must be an integer")
    resolvedBuildNumber = null
} else {
    val buildNumber =
        when {
            explicitBuildNumber != null -> parseCounter(explicitBuildNumber, "PD_BUILD_NUMBER")
            else -> {
                val allocate = allocateOverride == true || isPackagingInvocation()
                resolveLocalCounter(stateFile, dateCode, allocate)
            }
        }
    resolvedBuildNumber = buildNumber
    resolvedVersionCode = "$dateCode${buildNumber.toString().padStart(2, '0')}".toLong().let { value ->
        require(value <= Int.MAX_VALUE) {
            "versionCode $value exceeds Android's maximum ${Int.MAX_VALUE}"
        }
        value.toInt()
    }
}

rootProject.extensions.extraProperties["phoneDiaryVersionCode"] = resolvedVersionCode
rootProject.extensions.extraProperties["phoneDiaryVersionDate"] = dateCode
rootProject.extensions.extraProperties["phoneDiaryBuildNumber"] = resolvedBuildNumber

tasks.register("phoneDiaryVersion") {
    group = "phone diary"
    description = "Print the resolved Phone Diary versionCode and build components."
    doLast {
        println("PHONE_DIARY_VERSION_CODE=$resolvedVersionCode")
        println("PHONE_DIARY_VERSION_DATE=$dateCode")
        println("PHONE_DIARY_BUILD_NUMBER=${resolvedBuildNumber ?: "explicit"}")
        println("PHONE_DIARY_STATE_FILE=${stateFile.toAbsolutePath()}")
    }
}
