plugins {
    java
}

// Just the agent jar, for -javaagent; its dependencies come through testImplementation.
val agentJar = configurations.create("agentJar") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    agentJar(project(path = ":agent", configuration = "agentJar"))
    testImplementation(project(path = ":agent", configuration = "agentJar"))
    testImplementation(project(":disassemble"))
    testImplementation(project(":analyse"))

    testImplementation(platform("org.junit:junit-bom:5.14.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Every test JVM runs with the agent, and the compile commands the tests rely on.
tasks.withType<Test>().configureEach {
    // -Pinstructive.listing=true: StringSumTest prints the listing of each method it analyses.
    providers.gradleProperty("instructive.listing").orNull?.let { systemProperty("instructive.listing", it) }
    // -Pinstructive.tsv: StringSumTest, SlowInstructionTest and DispatchAttributionTest write each method they analyse as an analyse test
    // listing, with the test results (so the container script's report copy includes them).
    if (providers.gradleProperty("instructive.tsv").isPresent) {
        val listings = reports.junitXml.outputLocation.dir("listings")
        jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dinstructive.tsv=${listings.get().asFile.absolutePath}") })
    }
    // The agent's native unit tests run wherever its integration tests do, CI included.
    dependsOn(":agent:nativeTest")
    // CommandLineToolTest runs the command-line tool as it is distributed.
    dependsOn(":cli:dist")
    val cli = project(":cli").layout.buildDirectory.dir("instructive")
    inputs.dir(cli)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dinstructive.cli=${cli.get().asFile.absolutePath}") })
    inputs.files(agentJar)
    // The JIT's log: what was compiled, at which tier and with which compile id, what was
    // made not entrant, and (JDK 17's sweeper) flushed. One file per test JVM, with the
    // test results, so CI's uploaded reports carry it when a job fails.
    val jitLogs = reports.junitXml.outputLocation.dir("jit")
    doFirst {
        // Only this run's logs: they're named by process id.
        jitLogs.get().asFile.deleteRecursively()
        jitLogs.get().asFile.mkdirs()
    }
    // The sweeper that flushed cold and replaced code went in JDK 20, and its log tags
    // with it. The tests run on the JDK running Gradle.
    val sweeper = if (JavaVersion.current() < JavaVersion.VERSION_20) ",codecache+sweep=debug" else ""
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Xlog:jit+compilation=debug,codecache=debug$sweeper:file=${jitLogs.get().asFile.absolutePath}/jit-%p.log:uptime,tid:filecount=0")
    })
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-javaagent:${agentJar.singleFile.absolutePath}",
            "--enable-native-access=ALL-UNNAMED",
            "-XX:CompileCommand=quiet",
            // Hash codes of arrays and strings as scalar loops rather than the SIMD
            // intrinsic, where the JDK honours it (a JDK 21 x86-64 runner with AVX2 didn't;
            // DependencyChainTest hashes with a loop of its own). The flag doesn't exist on
            // every JDK.
            "-XX:+IgnoreUnrecognizedVMOptions",
            "-XX:+UnlockDiagnosticVMOptions",
            "-XX:-UseVectorizedHashCodeIntrinsic",
            "-XX:CompileCommand=exclude,instructive.agenttest.CodeCacheTest::interpretedLoop",
            // DispatchAttributionTest: a compiled loop calling a method that stays
            // interpreted, through a C2I adapter.
            "-XX:CompileCommand=exclude,instructive.agenttest.DispatchAttributionTest::interpreted",
            "-XX:CompileCommand=dontinline,instructive.agenttest.DispatchAttributionTest::callInterpreted",
            // StubRoutinesTest: an interpreted method calling the dsin stub from a compiled loop.
            "-XX:CompileCommand=exclude,instructive.agenttest.StubRoutinesTest::interpretedSines",
            // DependencyChainTest profiles these as methods of their own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.DependencyChainTest::encodeDeltas",
            "-XX:CompileCommand=dontinline,instructive.agenttest.DependencyChainTest::decodeDeltas",
            "-XX:CompileCommand=dontinline,instructive.agenttest.DependencyChainTest::hashCode",
            "-XX:CompileCommand=dontinline,instructive.agenttest.MemoryRecurrenceTest::*",
            // NotUnrolledLoopTest: limit() stays a call in the loop's condition, and each
            // loop is profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.NotUnrolledLoopTest::*",
            "-XX:CompileCommand=dontinline,instructive.agenttest.PointerChasingTest::sum*",
            // HottestMethodsTest's mixed work as four compiled methods, whatever C2 inlines.
            "-XX:CompileCommand=dontinline,instructive.agenttest.HottestMethodsTest::work*",
            "-XX:CompileCommand=dontinline,instructive.agenttest.FailedCheckTest::sum*",
            "-XX:CompileCommand=dontinline,instructive.agenttest.UnpredictableBranchTest::dispatchRandom",
            "-XX:CompileCommand=dontinline,instructive.agenttest.UnpredictableBranchTest::chainRandom",
            "-XX:CompileCommand=dontinline,instructive.agenttest.UnpredictableBranchTest::select",
            // MegamorphicCallTest's loops, each a method of its own, and the one receiver
            // type's method kept out of line, so its loop has a call to look at.
            "-XX:CompileCommand=dontinline,instructive.agenttest.MegamorphicCallTest::sum*",
            "-XX:CompileCommand=dontinline,instructive.agenttest.MegamorphicCallTest\$Square::area",
            // MissedVectorisationTest's kernels, each profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.MissedVectorisationTest::daxpy*",
            "-XX:CompileCommand=dontinline,instructive.agenttest.MissedVectorisationTest::intersect",
            // FetchInLoopTest's loops, each profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.FetchInLoopTest::*",
            // AllocationInLoopTest's loops, each profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.AllocationInLoopTest::*",
            // G1BarrierTest's loops, each profiled as a method of its own, and the container's
            // add kept out of line, as RoaringBitmap's polymorphic Container.add was.
            "-XX:CompileCommand=dontinline,instructive.agenttest.G1BarrierTest::store",
            "-XX:CompileCommand=dontinline,instructive.agenttest.G1BarrierTest::selfAssigning",
            "-XX:CompileCommand=dontinline,instructive.agenttest.G1BarrierTest::checked",
            "-XX:CompileCommand=dontinline,instructive.agenttest.G1BarrierTest\$Container::add",
            // CardMarkTest's loops, each profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.CardMarkTest::store*",
            // SlowInstructionTest's kernels, each profiled as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.SlowInstructionTest::*",
            // DispatchAttributionTest profiles the loop as a method of its own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.DispatchAttributionTest::sumAreas",
            // MethodNamesTest looks for these as compiled methods of their own.
            "-XX:CompileCommand=dontinline,instructive.agenttest.MethodNamesTest::twice",
            "-XX:CompileCommand=dontinline,instructive.agenttest.MethodNamesTest::thrice",
            "-XX:CompileCommand=dontinline,instructive.agenttest.MethodNamesTest::half",
        )
    })
}

// Tests tagged "small-counter-storage" need a JVM of their own, whose counter storage
// is too small for every sampled method.
val smallCounterStorageTest = tasks.register<Test>("smallCounterStorageTest") {
    description = "Runs the tests that need the per-PC counter storage to fill up."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("small-counter-storage")
    }
    systemProperty("instructive.counterCapacity", "1024")
}

// Tests tagged "no-superword" need a JVM of their own, in which C2 doesn't vectorise.
val noSuperWordTest = tasks.register<Test>("noSuperWordTest") {
    description = "Runs the tests that need C2's superword pass, its vectoriser, turned off."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("no-superword")
    }
    jvmArgs("-XX:-UseSuperWord")
}

// Tests tagged "card-mark" need the Serial or Parallel collector, whose store barrier marks
// cards unconditionally, or with -XX:+UseCondCardMark checks them first: one JVM each.
val parallelGcTest = tasks.register<Test>("parallelGcTest") {
    description = "Runs the tests that need the Parallel collector."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("card-mark")
    }
    jvmArgs("-XX:+UseParallelGC")
}
val condCardMarkTest = tasks.register<Test>("condCardMarkTest") {
    description = "Runs the tests that need the Serial collector with -XX:+UseCondCardMark."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("card-mark")
    }
    jvmArgs("-XX:+UseSerialGC", "-XX:+UseCondCardMark")
}

// Tests tagged "g1-barrier" need G1 with a small heap, so a full GC promotes an array to
// an old region of known size (1 MiB at 128 MiB).
val g1BarrierTest = tasks.register<Test>("g1BarrierTest") {
    description = "Runs the tests that need G1 with a 128 MiB heap."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("g1-barrier")
    }
    jvmArgs("-XX:+UseG1GC", "-Xmx128m")
}

// Tests tagged "no-escape-analysis" need a JVM of their own, in which C2 doesn't remove
// allocations that don't escape: whether it can depends on what it inlines, which varies
// between JDKs and machines.
val noEscapeAnalysisTest = tasks.register<Test>("noEscapeAnalysisTest") {
    description = "Runs the tests that need C2's escape analysis turned off."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("no-escape-analysis")
    }
    jvmArgs("-XX:-DoEscapeAnalysis")
}

tasks.test {
    useJUnitPlatform {
        excludeTags("small-counter-storage", "no-superword", "no-escape-analysis", "card-mark", "g1-barrier")
    }
    // So that running the tests (as CI does) runs these too.
    dependsOn(smallCounterStorageTest, noSuperWordTest, noEscapeAnalysisTest, parallelGcTest, condCardMarkTest, g1BarrierTest)
}



