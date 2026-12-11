data class RelayTagVersion(val code: Int, val name: String)

fun runRelayGit(vararg args: String): String? = try {
    val proc = ProcessBuilder(listOf("git") + args.toList())
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    if (proc.waitFor() == 0 && out.isNotBlank()) out else null
} catch (_: Exception) {
    null
}

fun parseRelayVersionTag(tag: String): RelayTagVersion {
    val m = Regex("""^v(\d+)\.(\d+)\.(\d+)(?:-rc\.(\d+))?$""").matchEntire(tag)
        ?: throw GradleException(
            "Invalid Relay SMS release tag '$tag'. Expected vMAJOR.MINOR.PATCH or vMAJOR.MINOR.PATCH-rc.N"
        )
    val major = m.groupValues[1].toInt()
    val minor = m.groupValues[2].toInt()
    val patch = m.groupValues[3].toInt()
    val rcStr = m.groupValues[4]
    if (major !in 0..2000 || minor !in 0..99 || patch !in 0..99) {
        throw GradleException(
            "Version numbers out of monotonic bounds in '$tag' (major 0..2000, minor/patch 0..99)."
        )
    }
    val offset = if (rcStr.isEmpty()) {
        99
    } else {
        val rc = rcStr.toInt()
        if (rc !in 1..98) {
            throw GradleException("RC number in '$tag' must be 1..98 (final releases use offset 99).")
        }
        rc
    }
    val code = major * 1_000_000 + minor * 10_000 + patch * 100 + offset
    return RelayTagVersion(code = code, name = tag.removePrefix("v"))
}

val explicitTag = providers.gradleProperty("RELAYSMS_VERSION_TAG").orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: providers.environmentVariable("RELAYSMS_VERSION_TAG").orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: if (providers.environmentVariable("GITHUB_REF_TYPE").orNull == "tag") {
        providers.environmentVariable("GITHUB_REF_NAME").orNull?.trim()?.takeIf { it.isNotEmpty() }
    } else {
        null
    }
    ?: runRelayGit("describe", "--tags", "--exact-match", "HEAD")

val resolvedVersion: RelayTagVersion = if (explicitTag != null) {
    parseRelayVersionTag(explicitTag)
} else {
    val ancestorTag = runRelayGit("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*")
    val shortSha = runRelayGit("rev-parse", "--short=7", "HEAD") ?: "local"
    if (ancestorTag != null) {
        val base = parseRelayVersionTag(ancestorTag)
        RelayTagVersion(code = base.code, name = "${base.name}-dev.$shortSha")
    } else {
        RelayTagVersion(code = 2, name = "0.0.0-dev.$shortSha")
    }
}

project.extensions.extraProperties["relayVersionCode"] = resolvedVersion.code
project.extensions.extraProperties["relayVersionName"] = resolvedVersion.name
