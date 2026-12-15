package instructive.analyse.report;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingWriter;
import instructive.recording.Stub;
import instructive.recording.StubCall;
import instructive.recording.Window;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HotspotsTest {
    private static final Environment ENVIRONMENT = new Environment(1, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
            "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, List.of());

    // HotSpot added a stub to the blob between the windows: one entry, with the code that
    // has it.
    @Test
    void mergesAStubBlobAcrossItsStubCounts() {
        byte[] before = new byte[0x100];
        byte[] after = new byte[0x100];
        after[0x80] = 1;
        MethodRecord first = blob(3, new int[] {0x10}, new int[] {2}, before);
        MethodRecord second = blob(4, new int[] {0x10, 0x80}, new int[] {1, 5}, after);
        // A compiled method keeps a record per compilation.
        MethodRecord compiled = new MethodRecord(0x40, 0x9000, 1, 7, 0x80, 0x100, 4, "LK;", "k", "()V", false,
                new int[] {0}, new int[] {1}, new byte[0x100], -1);
        MethodRecord recompiled = new MethodRecord(0x40, 0x9000, 1, 8, 0x80, 0x100, 4, "LK;", "k", "()V", false,
                new int[] {0}, new int[] {1}, new byte[0x100], -1);
        Recording recording = new Recording(ENVIRONMENT, List.of(
                new Window(0, 1, 1, 0, 2, 0, 0, List.of(first, compiled)),
                new Window(1, 2, 1, 0, 6, 0, 0, List.of(second, recompiled))),
                List.of(new Stub(0x5010, 0x20, "jint_arraycopy"), new Stub(0x5080, 0x10, "copy_byte_f")));
        Hotspots hotspots = Hotspots.of(recording);
        // The blob isn't a hotspot: only the compiled methods are ranked.
        assertEquals(2, hotspots.methods().size());
        assertTrue(hotspots.methods().stream().noneMatch(MethodRecord::isStubBlob));
        assertEquals(1, hotspots.stubBlobs().size());
        MethodRecord merged = hotspots.stubBlobs().get(0);
        assertEquals("StubRoutines.finalstubs", merged.name());
        assertEquals(4, merged.compileId());
        assertEquals(8, merged.count());
        assertArrayEquals(after, merged.code());
        assertEquals(3, merged.countAt(0x10));
        assertEquals(5, merged.countAt(0x80));
        assertEquals("copy_byte_f", recording.stubAt(merged.codeBegin() + 0x80).orElseThrow().name());
    }

    // Samples in stubs, linked to the calls that reached them: by call, then by stub.
    @Test
    void groupsStubCallsByCallAndStub(@TempDir Path directory) throws IOException {
        MethodRecord blob = blob(2, new int[] {0x10, 0x80, 0x84}, new int[] {1, 5, 3}, new byte[0x100]);
        MethodRecord caller = new MethodRecord(0x40, 0x9000, 10, 7, 0x80, 0x100, 4, "LK;", "copy", "([I[I)V", false,
                new int[] {0x20, 0x40}, new int[] {1, 9}, null, -1);
        List<StubCall> calls = List.of(new StubCall(0x9040, 7, 0x5010, 1), new StubCall(0x9040, 7, 0x5080, 5),
                new StubCall(0x9040, 7, 0x5084, 3));
        Recording recording = new Recording(ENVIRONMENT, List.of(new Window(0, 1, 19, 0, 2, 0, 0,
                List.of(blob, caller), calls, 2)),
                List.of(new Stub(0x5010, 0x20, "jint_disjoint_arraycopy"), new Stub(0x5080, 0x10, "copy_byte_f")));
        Hotspots hotspots = Hotspots.of(recording);
        List<Hotspots.StubCallSite> sites = hotspots.stubCalls(caller);
        assertEquals(1, sites.size());
        assertEquals(0x40, sites.get(0).offset());
        assertEquals(9, sites.get(0).samples());
        assertEquals(List.of(Map.entry("copy_byte_f", 8L), Map.entry("jint_disjoint_arraycopy", 1L)),
                sites.get(0).stubs());
        assertEquals(List.of(caller), hotspots.methods());

        Path file = directory.resolve("stubs.rec");
        RecordingWriter.write(recording, file);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(0, Main.run(new String[] {"hotspots", file.toString()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(out, true, StandardCharsets.UTF_8)));
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("calls into StubRoutines at +0x40: 9 samples there, in copy_byte_f 8, "
                + "jint_disjoint_arraycopy 1 (gantt splices them in)"), text);
        // Intrinsics are seen only through their callers: no blob is listed.
        assertTrue(!text.contains("StubRoutines.finalstubs"), text);
        assertTrue(!text.contains("#2 "), text);
        assertTrue(text.contains("2 sample(s) in StubRoutines (intrinsics) whose compiled caller wasn't found"), text);
    }

    private static MethodRecord blob(int stubs, int[] offsets, int[] counts, byte[] code) {
        long total = 0;
        for (int count : counts) {
            total += count;
        }
        return new MethodRecord(0x40, 0x5000, total, stubs, 0x40, 0x100, -1, MethodRecord.STUB_CLASS, "finalstubs", "",
                false, offsets, counts, code, -1);
    }
}
