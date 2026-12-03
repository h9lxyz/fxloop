package org.lab59.fxloop.server.cli

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CliTest {
    @Test
    fun jdkCheckVerdicts() {
        assertThat(JdkCheck.problem(21, true)).isNull()
        assertThat(JdkCheck.problem(17, true)).contains("too old")
        assertThat(JdkCheck.problem(11, true)).contains("too old")
        assertThat(JdkCheck.problem(21, false)).contains("JRE")
    }

    @Test
    fun reportExitCode() {
        val props = mapOf("java.version" to "21.0.1", "java.vendor" to "X", "java.home" to "/jdk")
        val ok = JdkCheck.report("1.0", "abc", props, 21, true)
        assertThat(ok.second).isZero()
        assertThat(ok.first).hasSizeLessThanOrEqualTo(5)
        assertThat(ok.first[0]).isEqualTo("fxloop-server 1.0 (commit abc)")
        assertThat(JdkCheck.report("1.0", "abc", props, 21, false).second).isNotZero()
    }

    @Test
    fun seedsStandardLayoutWithMetadata(@TempDir repo: Path) {
        val written = SeedLocalRepo.seed(repo)
        val g = repo.resolve("org/lab59/fxloop")
        val skipped = SeedLocalRepo.missing()
        for (c in SeedLocalRepo.COORDS) {
            val a = g.resolve(c.artifactId)
            if (c in skipped) { // this server build was made without the Gradle plugin in mavenLocal
                assertThat(c.optional).isTrue()
                assertThat(a).doesNotExist()
                continue
            }
            val v = Files.list(a).use { s -> s.filter { Files.isDirectory(it) }.toList() }.single()
            val ver = v.fileName.toString()
            assertThat(v.resolve("${c.artifactId}-$ver.pom")).isRegularFile()
            if (c.jar) assertThat(v.resolve("${c.artifactId}-$ver${c.classifier?.let { "-$it" } ?: ""}.jar")).isNotEmptyFile()
            if (c.module) assertThat(v.resolve("${c.artifactId}-$ver.module")).isNotEmptyFile()
            assertThat(a.resolve("maven-metadata-local.xml")).content().contains("<version>$ver</version>")
            if (ver.endsWith("-SNAPSHOT")) {
                assertThat(v.resolve("maven-metadata-local.xml")).content()
                    .contains("<localCopy>true</localCopy>", "<extension>pom</extension>")
                if (c.module) assertThat(v.resolve("maven-metadata-local.xml")).content().contains("<extension>module</extension>")
                if (c.classifier != null) assertThat(v.resolve("maven-metadata-local.xml")).content().contains("<classifier>${c.classifier}</classifier>")
            }
        }
        assertThat(written).allSatisfy { assertThat(it).startsWith(g) }
        // Only org/lab59/fxloop is touched.
        assertThat(Files.list(repo).use { s -> s.map { it.fileName.toString() }.toList() }).containsExactly("org")
        assertThat(Files.list(repo.resolve("org")).use { s -> s.map { it.fileName.toString() }.toList() }).containsExactly("lab59")
        assertThat(Files.list(repo.resolve("org/lab59")).use { s -> s.map { it.fileName.toString() }.toList() }).containsExactly("fxloop")
        // Idempotent, and a second version is added to the artifact metadata, not replacing it.
        SeedLocalRepo.seed(repo)
        assertThat(g.resolve("fxloop-agent/maven-metadata-local.xml")).content().containsOnlyOnce("<version>")
    }

    @Test
    fun seedSkipsOptionalArtifactsThatAreNotBundled(@TempDir repo: Path) {
        val pom = "<project><groupId>org.lab59.fxloop</groupId><artifactId>x</artifactId><version>9.9.9</version></project>".toByteArray()
        val source = { name: String -> if (name.startsWith("fxloop-gradle-plugin") || name.startsWith("org.lab59.fxloop.gradle.plugin")) null
            else if (name.endsWith(".pom")) pom.inputStream() else byteArrayOf(1).inputStream() }
        assertThat(SeedLocalRepo.missing(source = source).map { it.artifactId }).containsExactly("fxloop-gradle-plugin", "org.lab59.fxloop.gradle.plugin")
        SeedLocalRepo.seed(repo, source = source)
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-maven-plugin/9.9.9/fxloop-maven-plugin-9.9.9.jar")).isNotEmptyFile()
        // the server jar is stored under its `all` classifier, as the run goals resolve it
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-server/9.9.9/fxloop-server-9.9.9-all.jar")).isNotEmptyFile()
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-server/9.9.9/fxloop-server-9.9.9.jar")).describedAs("main-name alias for Gradle's mavenLocal").isNotEmptyFile()
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-server/9.9.9/fxloop-server-9.9.9.pom")).isRegularFile()
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-server/9.9.9/maven-metadata-local.xml")).doesNotExist() // not a SNAPSHOT
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-gradle-plugin")).doesNotExist()
        assertThat(repo.resolve("org/lab59/fxloop/org.lab59.fxloop.gradle.plugin")).doesNotExist()
        // and with everything bundled, the Gradle plugin gets its module metadata and the marker its POM
        val full = { name: String -> if (name.endsWith(".pom")) pom.inputStream() else byteArrayOf(1).inputStream() }
        SeedLocalRepo.seed(repo, source = full)
        assertThat(repo.resolve("org/lab59/fxloop/fxloop-gradle-plugin/9.9.9/fxloop-gradle-plugin-9.9.9.module")).isNotEmptyFile()
        assertThat(repo.resolve("org/lab59/fxloop/org.lab59.fxloop.gradle.plugin/9.9.9/org.lab59.fxloop.gradle.plugin-9.9.9.pom")).isRegularFile()
    }

    @Test
    fun serverPomCarriesTheVersion() {
        assertThat(SeedLocalRepo.pomVersion(SeedLocalRepo.serverPom("1.2.3").toByteArray())).isEqualTo("1.2.3")
        assertThat(SeedLocalRepo.serverPom("1.2.3")).contains("<artifactId>fxloop-server</artifactId>", "<packaging>jar</packaging>")
    }

    @Test
    fun usageNamesEveryCommand() {
        val u = org.lab59.fxloop.server.usage()
        assertThat(u).contains("--version").contains("doctor").contains("setup").contains("--seed-local-repo")
            .contains("--tool-reference").contains("INSTALL.md").contains("--stdio").contains("attach")
    }

    @Test
    fun bareInteractiveTtyGuardRespectsStdioAndSidecar() {
        assertThat(org.lab59.fxloop.server.shouldRefuseInteractiveStdio(emptyArray(), sidecar = false, interactive = true)).isTrue()
        assertThat(org.lab59.fxloop.server.shouldRefuseInteractiveStdio(arrayOf("--project-dir=app"), sidecar = false, interactive = true)).isTrue()
        assertThat(org.lab59.fxloop.server.shouldRefuseInteractiveStdio(arrayOf("--stdio"), sidecar = false, interactive = true)).isFalse()
        assertThat(org.lab59.fxloop.server.shouldRefuseInteractiveStdio(emptyArray(), sidecar = true, interactive = true)).isFalse()
        assertThat(org.lab59.fxloop.server.shouldRefuseInteractiveStdio(emptyArray(), sidecar = false, interactive = false)).isFalse()
        assertThat(org.lab59.fxloop.server.isInteractiveTerminal(null)).isFalse()
        val notice = org.lab59.fxloop.server.ttyNotice("1.2.3")
        assertThat(notice).contains("fxloop-server 1.2.3").contains("attach").contains("setup").contains("--stdio").contains("--help")
        assertThat(org.lab59.fxloop.server.INSTRUCTIONS)
            .contains("never launch fxloop-server.jar via shell")
            .contains("fx_get_app_status")
            .contains("attach")
    }

    @Test
    fun launchModeIsAServerKey(@TempDir dir: Path) {
        assertThat(org.lab59.fxloop.server.Config.load(emptyMap(), emptyArray(), dir).launchMode).isNull()
        assertThat(org.lab59.fxloop.server.Config.load(mapOf("FXLOOP_LAUNCH_MODE" to "modulepath"), emptyArray(), dir).launchMode).isEqualTo("modulepath")
        Files.writeString(dir.resolve("fxloop.properties"), "launch-mode=Classpath\n")
        assertThat(org.lab59.fxloop.server.Config.load(emptyMap(), emptyArray(), dir).launchMode).isEqualTo("classpath")
    }

    @Test
    fun pomVersionFallsBackToParent() {
        val pom = "<project><parent><version>2.0</version></parent></project>".toByteArray()
        assertThat(SeedLocalRepo.pomVersion(pom)).isEqualTo("2.0")
    }
}
