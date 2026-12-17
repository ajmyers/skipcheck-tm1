// SPDX-License-Identifier: Apache-2.0

// Baseline for every Java subproject: toolchain, compiler flags, JUnit
import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone

plugins {
	java
	id("io.freefair.lombok")
	// Error Prone: compile-time bug patterns, as errors because of -Werror below
	id("net.ltgt.errorprone")
}

val libs = the<VersionCatalogsExtension>().named("libs")

// Lombok: compile-time only, never a runtime dependency of published libraries.
// The plugin also runs delombok for Javadoc, so generated methods are documented.
lombok {
	version = libs.findVersion("lombok").get().requiredVersion
}

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(27)
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.errorprone {
		// Lombok's generated code is Lombok's business
		disableWarningsInGeneratedCode = true
		// NullAway: in @NullMarked packages, nothing is null unless declared @Nullable (JSpecify)
		option("NullAway:OnlyNullMarked", "true")
		option("NullAway:JSpecifyMode", "true")
		check("NullAway", if (name.contains("Test")) CheckSeverity.OFF else CheckSeverity.ERROR)
		// It takes every {@snippet} without an inline body for a mistake, but the usage examples are
		// external snippets ({@snippet class=... region=...}), which have none by design
		disable("InvalidSnippet")
	}
	options.encoding = "UTF-8"
	options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-serial,-processing,-options"))
	// Warnings fail the build: a "static method called on an instance" warning once hid a real bug
	options.compilerArgs.add("-Werror")
}

// Java layout: Spring Java Format (tabs, Spring's style). `./gradlew format` fixes it; checkFormat
// is part of check, so unformatted code fails the build. -PformatFiles=a.java,b.java (paths from
// the repository root) narrows format to those files; the pre-commit hook uses this.
// Hand-written sources only: generated ones (under build/) are the generator's business
val buildDirectory = layout.buildDirectory.get().asFile
val javaSourceDirs = provider {
	the<SourceSetContainer>().flatMap { it.allJava.srcDirs }.filter { !it.startsWith(buildDirectory) }
}
val javaSources = files(javaSourceDirs).asFileTree.matching { include("**/*.java") }
val formatOnly = providers.gradleProperty("formatFiles").orNull?.split(",")?.filter { it.isNotBlank() }?.map { rootDir.resolve(it) }
val format by tasks.registering(FormatJava::class) {
	group = "formatting"
	description = "Formats Java sources with Spring Java Format."
	if (formatOnly == null) {
		source.from(javaSources)
	}
	else {
		val dirs = javaSourceDirs.get()
		source.from(formatOnly.filter { f -> f.isFile && dirs.any { f.startsWith(it) } })
	}
}
val checkFormat by tasks.registering(CheckJavaFormat::class) {
	group = "verification"
	description = "Fails if any Java source isn't formatted with Spring Java Format."
	source.from(javaSources)
	report = layout.buildDirectory.file("reports/check-format.txt")
	mustRunAfter(format)
}
tasks.named("check") {
	dependsOn(checkFormat)
}

tasks.withType<Test>().configureEach {
	useJUnitPlatform()

	// Tests against a real TM1 run only when one of these points at a TM1 install (see
	// tm1-testcontainers), and skip otherwise. Gradle doesn't track environment variables, so
	// declare them as inputs: otherwise a run that skipped could be reused from the build cache
	// after TM1 is configured, and the TM1 tests would never run.
	//
	// They're read here, while the build is configured, not lazily when the task runs: the test
	// JVM gets the environment Gradle had when it configured the task, and the configuration cache
	// keeps that environment with the task. Only a variable read during configuration is part of
	// the cache's key, so a lazy read let a run reuse the last run's TM1 source (probeTm1 with
	// TM1_ENGINE_BUNDLE_DIR probed the TM1_HOME_DIR of the run before, #515). Read now, a change to
	// any of them configures the build anew, and the test JVM gets the new value.
	for (name in listOf(
		"TM1_PRIVATE_IMAGE", "TM1_HOME_DIR", "TM1_INSTALL_VOLUME", "TM1_BUNDLE_DIR",
		"TM1_BUNDLE", "TM1_BUNDLE_URL", "TM1_BUNDLE_SHA256", "TM1_SERVER_IMAGE",
		// ...or one already running, for tm1-client's live tests (LiveTm1)
		"TM1_URL", "TM1_USER", "TM1_NAMESPACE", "TM1_VERIFY", "TM1_DIALECT",
		// ...and TM1 v12
		"TM1_ENGINE_PRIVATE_IMAGE", "TM1_ENGINE_HOME_DIR", "TM1_ENGINE_INSTALL_VOLUME", "TM1_ENGINE_BUNDLE_DIR",
		"TM1_ENGINE_BUNDLE", "TM1_ENGINE_BUNDLE_URL", "TM1_ENGINE_BUNDLE_SHA256", "TM1_ENGINE_IMAGE",
		// ...with Keycloak for its OIDC tests
		"KEYCLOAK_IMAGE",
		// ...and TM1 Web, for tests that need it too
		"TM1_WEB_PRIVATE_IMAGE", "TM1_WEB_HOME_DIR", "TM1_WEB_INSTALL_VOLUME", "TM1_WEB_BUNDLE_DIR",
		"TM1_WEB_BUNDLE", "TM1_WEB_BUNDLE_URL", "TM1_WEB_BUNDLE_SHA256", "TM1_WEB_IMAGE",
		// ...and PAW
		"PAW_ZIP", "PAW_BUNDLE_DIR", "PAW_ACCEPT_LICENSE",
		// ...and Cognos
		"COGNOS_PRIVATE_IMAGE", "COGNOS_INSTALL_VOLUME", "COGNOS_ZIP_DIR", "COGNOS_ZIP", "COGNOS_ZIP_URL",
		"COGNOS_ZIP_SHA256", "COGNOS_SERVER_IMAGE",
		// Opt-in switches for tests that write files (see tm1-client's metadata tests)
		"TM1_UPDATE_METADATA_SNAPSHOT", "TM1_UPDATE_VERSIONS_DOC", "TM1_PROBE", "TM1_CAPTURE_PAYLOADS",
		// ...and the probe's settings (tools/tm1-probe)
		"TM1_PROBE_SERVERS", "TM1_PROBE_ONLY",
	)) {
		inputs.property(name, providers.environmentVariable(name).orElse("").get())
	}
	// A password changes what a run can do too, but goes into Gradle's task history, and the
	// configuration cache's fingerprint, as a hash, not as itself: Sha256OfEnvironmentVariable
	// reads it, and the cache fingerprints what that returns
	inputs.property("TM1_PASSWORD", providers.of(Sha256OfEnvironmentVariable::class) {
		parameters.name = "TM1_PASSWORD"
	}.orElse("").get())

	// Which Docker the containers start on, and how Testcontainers uses it: docker-java and
	// Testcontainers read these from the test JVM's environment, so they're stale in a reused
	// configuration too (switching Docker daemons between runs kept the old one). Read for the
	// configuration cache only, not declared as task inputs: they decide where a test's containers
	// run, not what it checks, so a test that passed needn't run again for a different daemon.
	// Testcontainers takes any TESTCONTAINERS_<property>, so those go by prefix; DOCKER_AUTH_CONFIG
	// holds registry credentials, so only its hash. PATH stays out: it changes with every shell
	// and tool manager, and would reconfigure the build for nothing.
	for (name in listOf("DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH", "DOCKER_CONFIG")) {
		providers.environmentVariable(name).orNull
	}
	providers.of(Sha256OfEnvironmentVariable::class) {
		parameters.name = "DOCKER_AUTH_CONFIG"
	}.orNull
	providers.environmentVariablesPrefixedBy("TESTCONTAINERS_").get()
}

dependencies {
	"errorprone"(libs.findLibrary("errorprone-core").get())
	"errorprone"(libs.findLibrary("nullaway").get())
	"testImplementation"(platform(libs.findLibrary("junit-bom").get()))
	"testImplementation"(libs.findLibrary("junit-jupiter").get())
	"testImplementation"(libs.findLibrary("assertj-core").get())
	"testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
}
