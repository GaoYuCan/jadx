plugins {
	id("jadx-java")
	id("jadx-library")
	id("application")
	id("com.gradleup.shadow") version "8.3.8"
}

// Official MCP Java SDK is compiled for Java 17,
// so jadx-mcp itself requires Java 17+ at compile and runtime.
// The rest of jadx stays at Java 11.
java {
	sourceCompatibility = JavaVersion.VERSION_17
	targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(17)
}

dependencies {
	implementation(project(":jadx-core"))
	implementation(project(":jadx-plugins:jadx-dex-input"))
	implementation(project(":jadx-plugins-tools"))
	implementation(project(":jadx-commons:jadx-app-commons"))

	runtimeOnly(project(":jadx-plugins:jadx-kotlin-metadata"))
	runtimeOnly(project(":jadx-plugins:jadx-kotlin-source-debug-extension"))

	implementation("org.jcommander:jcommander:2.0")
	implementation("ch.qos.logback:logback-classic:1.5.32")
	implementation("com.google.code.gson:gson:2.13.2")

	// Official MCP Java SDK (bundles core, Jackson3, stdio and Servlet transports)
	implementation("io.modelcontextprotocol.sdk:mcp:2.2.0")
	implementation("org.eclipse.jetty:jetty-server:12.1.11")
	implementation("org.eclipse.jetty.ee11:jetty-ee11-servlet:12.1.11")

	testImplementation(project(":jadx-plugins:jadx-smali-input"))
}

application {
	applicationName = "jadx-mcp"
	mainClass.set("jadx.mcp.JadxMcpServer")
	applicationDefaultJvmArgs =
		listOf(
			"-XX:+IgnoreUnrecognizedVMOptions",
			"-Xms256M",
			"-XX:MaxRAMPercentage=70.0",
			"-XX:ParallelGCThreads=3",
			// disable zip checks (#1962)
			"-Djdk.util.zip.disableZip64ExtraFieldValidation=true",
			// Foreign API access for 'directories' library (Windows only)
			"--enable-native-access=ALL-UNNAMED",
		)
	applicationDistribution.from("$rootDir") {
		include("README.md")
		include("NOTICE")
		include("LICENSE")
	}
}

tasks.jar {
	manifest {
		attributes(mapOf("Main-Class" to application.mainClass.get()))
	}
}

tasks.shadowJar {
	isZip64 = true
	mergeServiceFiles()
	manifest {
		from(tasks.jar.get().manifest)
	}
}

// workaround to exclude shadowJar 'all' artifact from publishing to maven (mirrors jadx-gui)
project.components.withType(AdhocComponentWithVariants::class.java).forEach { c ->
	c.withVariantsFromConfiguration(project.configurations.shadowRuntimeElements.get()) {
		skip()
	}
}
