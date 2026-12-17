package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Decodes the machine code of real hot methods. */
class DisassemblyTest {
    private static final String COMPILED = "instructive.agenttest.CodeCacheTest.compiledLoop(J)J";

    private static final Disassembler disassembler =
            InstructionProfileFormatter.forArchitecture(System.getProperty("os.arch")).orElse(null);

    @BeforeAll
    static void needsADecoder() {
        assumeTrue(disassembler != null, "no decoder for " + System.getProperty("os.arch"));
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void decodesHotMethodsAndTheirSampledInstructions() {
        sample();
        List<InstructionProfile> hottest = new ArrayList<>();
        Sampler.forEachHottestMethod(10, profile -> hottest.add(profile.snapshot()));
        assertTrue(!hottest.isEmpty());
        for (InstructionProfile profile : hottest) {
            byte[] code = profile.machineCode().orElse(null);
            if (code == null) {
                continue;
            }
            List<Instruction> instructions = disassembler.decodeAll(code, profile.address());
            // Compiled code is nearly all decodable. On aarch64 the SVE C2 emits is decoded,
            // but rarer SVE (SVE2's widening operations, structure loads, prefetches...) is
            // only classified, as SIMD, so that counts as recognised too. The rest is data.
            long recognised = instructions.stream()
                    .filter(instruction -> instruction.isDecoded() || instruction.kind() == InstructionKind.SIMD)
                    .count();
            assertTrue(recognised >= 0.95 * instructions.size(), () -> profile.name() + ": " + recognised + " of "
                    + instructions.size() + " recognised; not: " + instructions.stream()
                            .filter(instruction -> !instruction.isDecoded() && instruction.kind() != InstructionKind.SIMD)
                            .map(Instruction::toString).limit(20).toList());
            TreeMap<Long, Instruction> byAddress = new TreeMap<>();
            instructions.forEach(instruction -> byAddress.put(instruction.address(), instruction));
            for (int offset = 0; offset < Math.min(code.length, profile.profileLength()); offset++) {
                if (profile.count(offset) > 0) {
                    long pc = profile.address() + offset;
                    Map.Entry<Long, Instruction> containing = byAddress.floorEntry(pc);
                    Instruction sampled = containing == null ? null : containing.getValue();
                    int at = offset;
                    assertTrue(sampled != null && pc < sampled.address() + sampled.length(),
                            () -> profile.name() + ": sample at +" + at + " is in no instruction");
                    // Samples land on instruction starts, but for one exception: on x86-64 a
                    // sample in a StubRoutines stub, linked to the compiled call that entered
                    // it, is counted on the call's last byte (STUB_CALL_BACKOFF in
                    // stub_calls.h: the handler can't tell `call rel32` from `call r10`).
                    boolean start = sampled.address() == pc;
                    boolean callsLastByte = isCall(sampled) && pc == sampled.address() + sampled.length() - 1;
                    assertTrue(start || callsLastByte, () -> profile.name() + ": sample at +" + at
                            + " is inside " + sampled + ", not at its start or the last byte of a call");
                    assertTrue(sampled.isDecoded(), () -> profile.name() + ": sampled " + sampled);
                }
            }
        }
    }

    @Test
    void findsTheHotLoopsBackEdge() {
        sample();
        InstructionProfile[] loop = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (loop[0] == null && COMPILED.equals(profile.name())) {
                loop[0] = profile.snapshot();
            }
        });
        assertNotNull(loop[0]);
        InstructionProfile profile = loop[0];
        List<Instruction> instructions = disassembler.decodeAll(profile.machineCode().orElseThrow(), profile.address());
        long start = profile.address();
        long end = start + profile.methodSize();
        // A loop closes with a conditional branch back to an earlier instruction in the method.
        List<Instruction> backEdges = instructions.stream()
                .filter(instruction -> instruction.kind() == InstructionKind.CONDITIONAL_BRANCH)
                .filter(instruction -> instruction.branchTarget().getAsLong() < instruction.address())
                .filter(instruction -> instruction.branchTarget().getAsLong() >= start)
                .toList();
        assertTrue(!backEdges.isEmpty(), () -> String.join("\n", instructions.stream().map(Instruction::toString).toList()));
        // Most samples fall inside the hottest back-edge's loop body.
        long inLoop = 0;
        for (Instruction edge : backEdges) {
            long body = 0;
            for (long pc = edge.branchTarget().getAsLong(); pc < edge.address() + edge.length(); pc++) {
                body += profile.count((int) (pc - start));
            }
            inLoop = Math.max(inLoop, body);
        }
        long total = profile.sampled();
        long hot = inLoop;
        assertTrue(end > start && hot * 2 > total, () -> hot + " of " + total + " samples in the loop");
    }

    private static boolean isCall(Instruction instruction) {
        return instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL;
    }

    private static void sample() {
        assertTrue(Sampler.start());
        try {
            CodeCacheTest.compiledLoop(400);
        } finally {
            Sampler.stop();
        }
    }
}
