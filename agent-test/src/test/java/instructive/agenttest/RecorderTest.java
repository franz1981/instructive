package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.agent.ContinuousProfiler;
import instructive.agent.InstructionProfile;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import instructive.recording.Window;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecorderTest {
    private static final String COMPILED = "instructive.agenttest.CodeCacheTest.compiledLoop(J)J";

    @TempDir
    Path directory;

    @AfterEach
    void stop() throws InterruptedException {
        ContinuousProfiler.stop();
        Sampler.stop();
    }

    @Test
    void recordsWhatTheSamplerHolds() throws IOException {
        Path file = directory.resolve("profile.rec");
        Sampler.resetCounts();
        Recorder recorder = new Recorder(file);
        assertTrue(Sampler.start());
        CodeCacheTest.compiledLoop(400);
        Sampler.stop();
        Window window = recorder.capture();

        // Every sampled method, with the sampler's totals and non-zero counters.
        List<InstructionProfile> sampled = new ArrayList<>();
        Sampler.forEachMethod(profile -> {
            if (profile.total() > 0) {
                sampled.add(profile.snapshot());
            }
        });
        assertEquals(sampled.size(), window.methods().size());
        for (InstructionProfile profile : sampled) {
            MethodRecord method = find(window, profile.address(), profile.compileId());
            assertEquals(profile.name(), method.name());
            assertEquals(profile.total(), method.count(), method::toString);
            assertEquals(profile.compLevel(), method.compLevel());
            assertEquals(profile.methodSize(), method.codeSize());
            assertEquals(profile.profileLength(), method.profileLength());
            assertEquals(profile.hasMissingCounts(), method.missingCounts());
            assertEquals(profile.interpreterCall(), method.interpreterCall());
            CharBuffer counts = profile.counts();
            int nonZero = 0;
            for (int i = 0; i < counts.limit(); i++) {
                assertEquals(counts.get(i), method.countAt(i * profile.bytesPerCount()), method::toString);
                nonZero += counts.get(i) == 0 ? 0 : 1;
            }
            assertEquals(nonZero, method.pcOffsets().length);
        }
        assertTrue(window.compiled() > 0);
        assertTrue(window.startNanos() <= window.endNanos());

        MethodRecord loop = window.methods().stream().filter(m -> m.name().equals(COMPILED)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + COMPILED + " in " + window.methods()));
        assertNotNull(loop.code(), "the loop's machine code");
        assertEquals(loop.codeSize(), loop.code().length);
        for (int offset : loop.pcOffsets()) {
            assertTrue(offset < loop.code().length, () -> "sample at +" + offset + " beyond the code");
        }
        assertEquals("Linstructive/agenttest/CodeCacheTest;", loop.classSignature());
        assertEquals("compiledLoop", loop.methodName());
        assertEquals("(J)J", loop.methodSignature());

        recorder.close();
        assertEquals(new Recording(recorder.environment(), List.of(window)), RecordingReader.read(file));
    }

    @Test
    void describesTheJvm() {
        Environment environment = Recorder.currentEnvironment();
        assertEquals(System.getProperty("os.arch"), environment.osArch());
        assertEquals(System.getProperty("os.name"), environment.osName());
        assertEquals(System.getProperty("java.vm.version"), environment.vmVersion());
        assertEquals(Runtime.version().feature(), environment.javaFeatureVersion());
        assertEquals(Runtime.getRuntime().availableProcessors(), environment.cpuCount());
        boolean aarch64 = Set.of("aarch64", "arm64").contains(System.getProperty("os.arch"));
        assertEquals(aarch64 ? 2 : 0, environment.instructionSizeShift());
        assertTrue(Set.of("G1", "Parallel", "Serial", "Z", "Shenandoah", "Epsilon").contains(environment.gc()),
                environment.gc());
        assertTrue(environment.maxHeap() > 0);
        assertNotNull(environment.flag("UseCompressedOops"));
        assertNotNull(environment.flag("TieredCompilation"));
        // C2's vector width in bytes, ergonomic: NEON and SSE 16, AVX2 32, AVX-512 64, SVE its length.
        int maxVectorSize = Integer.parseInt(environment.flag("MaxVectorSize"));
        assertTrue(maxVectorSize >= 8 && maxVectorSize <= 256 && Integer.bitCount(maxVectorSize) == 1,
                "MaxVectorSize " + maxVectorSize);
        // Set on the test JVM's command line, so not at its default.
        assertEquals("true", environment.flag("UnlockDiagnosticVMOptions"));
        assertEquals("true", environment.flag("IgnoreUnrecognizedVMOptions"));
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("linux")) {
            assertTrue(environment.libc().startsWith("glibc 2.") || environment.libc().equals("musl"),
                    environment.libc());
        } else {
            assertEquals("", environment.libc());
        }
    }

    @Test
    void capturesCodeOncePerCompilation() throws IOException {
        Path file = directory.resolve("profile.rec");
        Sampler.resetCounts();
        Recorder recorder = new Recorder(file);
        assertTrue(Sampler.start());
        CodeCacheTest.compiledLoop(300);
        Window first = recorder.capture();
        Sampler.resetCounts();
        CodeCacheTest.compiledLoop(300);
        Sampler.stop();
        Window second = recorder.capture();

        MethodRecord before = first.methods().stream().filter(m -> m.name().equals(COMPILED)).findFirst().orElseThrow();
        MethodRecord after = find(second, before.codeBegin(), before.compileId());
        assertNotNull(before.code());
        assertNull(after.code(), "copied again");
        assertTrue(second.startNanos() == first.endNanos(), "windows are contiguous");

        recorder.close();
        Recording read = RecordingReader.read(file);
        assertArrayEquals(before.code(), find(read.windows().get(1), before.codeBegin(), before.compileId()).code(),
                "restored by the reader");
    }

    @Test
    void continuousProfilerWritesAFilePerEpoch() throws Exception {
        Path base = directory.resolve("continuous.rec");
        // Taken already, so skipped: never overwritten.
        Path taken = directory.resolve("continuous-0.rec");
        Files.writeString(taken, "not a recording");
        assertTrue(ContinuousProfiler.start(Duration.ofMillis(100), base));
        long before = ContinuousProfiler.resets();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (ContinuousProfiler.resets() - before < 2 && System.nanoTime() < deadline) {
            CodeCacheTest.compiledLoop(50);
        }
        assertTrue(ContinuousProfiler.stop());
        assertFalse(Sampler.isRunning());

        assertEquals("not a recording", Files.readString(taken));
        assertFalse(Files.exists(base), "the base name itself isn't written");
        // An epoch per reset, and the last one, finished when stopping: files 1, 2, 3...
        List<Window> windows = new ArrayList<>();
        for (long epoch = 1; Files.exists(ContinuousProfiler.epochFile(base, epoch)); epoch++) {
            Recording recording = RecordingReader.read(ContinuousProfiler.epochFile(base, epoch));
            assertEquals(1, recording.windows().size(), "one window per file");
            Window window = recording.windows().get(0);
            windows.add(window);
            // Each file stands alone: a method's code is in every file it was sampled in.
            for (MethodRecord method : window.methods()) {
                assertTrue(method.count() > 0);
                if (method.name().equals(COMPILED)) {
                    assertNotNull(method.code(), () -> "no code for the loop in epoch " + windows.size());
                }
            }
        }
        assertTrue(windows.size() >= 3, () -> windows.size() + " epochs recorded");
        for (int i = 1; i < windows.size(); i++) {
            assertTrue(windows.get(i - 1).endNanos() <= windows.get(i).startNanos(), "epochs in order");
        }
        assertTrue(windows.stream().anyMatch(w -> w.methods().stream().anyMatch(m -> m.name().equals(COMPILED))),
                "the loop was recorded");
    }

    @Test
    void namesEpochFilesBeforeTheExtension() {
        Path parent = Path.of("recordings");
        assertEquals(parent.resolve("profile-3.rec"), ContinuousProfiler.epochFile(parent.resolve("profile.rec"), 3));
        assertEquals(parent.resolve("profile-0"), ContinuousProfiler.epochFile(parent.resolve("profile"), 0));
        // A leading dot isn't an extension.
        assertEquals(parent.resolve(".rec-12"), ContinuousProfiler.epochFile(parent.resolve(".rec"), 12));
        assertEquals(Path.of("a.b-1.rec"), ContinuousProfiler.epochFile(Path.of("a.b.rec"), 1));
    }

    private static MethodRecord find(Window window, long address, int compileId) {
        return window.methods().stream().filter(m -> m.codeBegin() == address && m.compileId() == compileId)
                .findFirst().orElseThrow(() -> new AssertionError("no method at " + Long.toHexString(address)
                        + " #" + compileId + " in " + window.methods()));
    }
}
