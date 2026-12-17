package instructive.release

/** What a release publishes, shared by the convention plugin and the root project's release tasks. */
object Release {
    /** The published modules, by project path. */
    val PROJECTS = listOf(":recording", ":disassemble", ":analyse", ":agent")

    /**
     * The native libraries the published agent jar must hold, exactly: those CI builds and
     * tests.
     */
    val NATIVE_PLATFORMS = listOf(
        "linux-x86_64", "linux-aarch64", "linux-musl-x86_64", "linux-musl-aarch64",
        "macos-x86_64", "macos-aarch64",
    )

    /** The local Maven repository the published modules are staged in, under the root build directory. */
    const val STAGING_DIRECTORY = "release/staging"

    const val URL = "https://github.com/richardstartin/instructive"

    /** A module's artifact id: its project name, prefixed so the coordinates make sense on their own. */
    fun artifactId(projectName: String) = "instructive-$projectName"
}
