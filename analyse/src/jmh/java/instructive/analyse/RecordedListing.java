package instructive.analyse;

import instructive.analyse.aarch64.Aarch64AllocationModel;
import instructive.analyse.aarch64.Aarch64BranchModel;
import instructive.analyse.aarch64.Aarch64CardMarkModel;
import instructive.analyse.aarch64.Aarch64CheckModel;
import instructive.analyse.aarch64.Aarch64InductionModel;
import instructive.analyse.aarch64.Aarch64InlineCacheModel;
import instructive.analyse.aarch64.Aarch64MemoryOrderingModel;
import instructive.analyse.aarch64.Aarch64VectorisationModel;
import instructive.analyse.x86.X86AllocationModel;
import instructive.analyse.x86.X86BranchModel;
import instructive.analyse.x86.X86CardMarkModel;
import instructive.analyse.x86.X86CheckModel;
import instructive.analyse.x86.X86InductionModel;
import instructive.analyse.x86.X86InlineCacheModel;
import instructive.analyse.x86.X86MemoryOrderingModel;
import instructive.analyse.x86.X86VectorisationModel;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import instructive.disassemble.x86.X86Disassembler;
import instructive.disassemble.x86.X86RegisterModel;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * A recorded method's code and samples, from the tests' listings (bytes, samples, then the
 * disassembly, tab-separated; {@code #} starts a comment, and a {@code # interpreter call: +0x60}
 * comment marks the call the agent saw entering the interpreter). A listing under
 * {@code x86/} is x86-64, any other AArch64.
 */
record RecordedListing(Architecture architecture, List<Instruction> code, Map<Long, Long> samples,
        long interpreterCall) {
    private static final long BASE = 0x1000;

    enum Architecture {
        AARCH64(new Aarch64Disassembler(), new Aarch64RegisterModel(), new Aarch64VectorisationModel(),
                new Aarch64MemoryOrderingModel(), new Aarch64AllocationModel(), new Aarch64CardMarkModel(),
                new Aarch64CheckModel(), new Aarch64BranchModel(), new Aarch64InlineCacheModel(), new Aarch64InductionModel()),
        X86(new X86Disassembler(), new X86RegisterModel(), new X86VectorisationModel(), new X86MemoryOrderingModel(),
                new X86AllocationModel(), new X86CardMarkModel(), new X86CheckModel(), new X86BranchModel(),
                new X86InlineCacheModel(), new X86InductionModel());

        final Disassembler disassembler;
        final RegisterModel registers;
        final VectorisationModel vectorisation;
        final MemoryOrderingModel ordering;
        final AllocationModel allocation;
        final CardMarkModel cardMarks;
        final CheckModel checks;
        final BranchModel branches;
        final InlineCacheModel inlineCaches;
        final InductionModel induction;

        Architecture(Disassembler disassembler, RegisterModel registers, VectorisationModel vectorisation,
                MemoryOrderingModel ordering, AllocationModel allocation, CardMarkModel cardMarks, CheckModel checks,
                BranchModel branches, InlineCacheModel inlineCaches, InductionModel induction) {
            this.disassembler = disassembler;
            this.registers = registers;
            this.vectorisation = vectorisation;
            this.ordering = ordering;
            this.allocation = allocation;
            this.cardMarks = cardMarks;
            this.checks = checks;
            this.branches = branches;
            this.inlineCaches = inlineCaches;
            this.induction = induction;
        }
    }

    /** The listing at {@code resource}, relative to {@code instructive/analyse}. */
    static RecordedListing load(String resource) {
        Architecture architecture = resource.startsWith("x86/") ? Architecture.X86 : Architecture.AARCH64;
        StringBuilder bytes = new StringBuilder();
        List<Long> counts = new ArrayList<>();
        long interpreterCall = -1;
        try (InputStream in = RecordedListing.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no resource " + resource);
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("# interpreter call: +0x")) {
                    interpreterCall = BASE + Long.parseLong(line.substring("# interpreter call: +0x".length()).trim(), 16);
                }
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\t");
                bytes.append(bytes.length() == 0 ? "" : " ").append(columns[0]);
                counts.add(Long.parseLong(columns[1]));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Instruction> code = architecture.disassembler.decodeAll(HexFormat.ofDelimiter(" ").parseHex(bytes), BASE);
        if (code.size() != counts.size()) {
            throw new IllegalStateException(resource + ": " + counts.size() + " rows decode as " + code.size() + " instructions");
        }
        Map<Long, Long> samples = new HashMap<>();
        for (int i = 0; i < code.size(); i++) {
            samples.put(code.get(i).address(), counts.get(i));
        }
        return new RecordedListing(architecture, code, samples, interpreterCall);
    }

    RegisterModel registers() {
        return architecture.registers;
    }

    long count(Instruction instruction) {
        return samples.getOrDefault(instruction.address(), 0L);
    }
}
