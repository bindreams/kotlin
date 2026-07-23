import org.gradle.api.Project
import java.io.File

plugins {
    id("common-configuration")
    id("test-federation-convention")
    id("com.autonomousapps.dependency-analysis")
}

project.removePrePushHookIfExists()

fun Project.removePrePushHookIfExists() {
    val prePushHookPath = rootProject.getGitDirectory().toPath()
        .resolve("hooks")
        .resolve("pre-push")
    java.nio.file.Files.deleteIfExists(prePushHookPath)
}

fun Project.getGitDirectory(): File {
    val dotGitFile = File(projectDir, ".git")

    if (!dotGitFile.isFile) return dotGitFile

    // `.git` is a file when this checkout is a linked worktree or a submodule. Its `gitdir:` line points at the
    // real git dir: `.../.git/worktrees/<name>` for a worktree (hooks are shared in the main `.git`) or
    // `.../.git/modules/<name>` for a submodule (that dir has its own `hooks`).
    val gitDirLink = dotGitFile.readLines().single { it.startsWith("gitdir: ") }.substringAfter("gitdir: ")
    val gitDir = File(gitDirLink).let { if (it.isAbsolute) it else File(projectDir, gitDirLink).canonicalFile }

    val worktreesMarker = gitDir.path.indexOf("/.git/worktrees/")
    return if (worktreesMarker != -1) File(gitDir.path.substring(0, worktreesMarker), ".git") else gitDir
}
