package instructive.disassemble.aarch64;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Register usage of instructions decoded by {@link Aarch64Disassembler}, worked out from
 * their mnemonic and operands.
 *
 * <p>Canonical names: {@code x0}-{@code x30} for general registers (whether written
 * {@code w} or {@code x}), {@code sp} for the stack pointer, {@code v0}-{@code v31}
 * for floating point, SIMD and SVE vector registers (whether written {@code b},
 * {@code h}, {@code s}, {@code d}, {@code q}, {@code v} or {@code z}, which overlap), and
 * {@code p0}-{@code p15} for SVE predicates (also written {@code pn}). The zero register
 * is left out.
 *
 * <p>Generally the first operand is written and the rest are read. The exceptions:
 * <ul>
 *   <li>compares, tests, conditional branches on a register, indirect branches, stores,
 *       prefetches and system register writes only read;</li>
 *   <li>loads write their destination(s) and read the address registers;</li>
 *   <li>pre- and post-indexed memory operands (by an immediate or a register) also write
 *       their base register;</li>
 *   <li>{@code movk}, {@code bfi} and {@code bfxil} read the destination too, since they
 *       only replace some of its bits, and so do the Advanced SIMD instructions that
 *       write one lane ({@code mov v0.s[1], w1}, {@code ld1 { v0.s }[1], [x0]}) or the
 *       high half ({@code xtn2}, {@code shrn2} and the other narrowing forms), or
 *       accumulate into the destination ({@code mla}, {@code fmla}, {@code bsl},
 *       {@code sdot}, {@code tbx}, {@code aese}, the SHA instructions...);</li>
 *   <li>atomics: {@code ldadd}/{@code swp} and friends read the operand register and write
 *       the loaded value, compare-and-swap reads both and writes back the comparison
 *       register, and store-exclusive writes its status register;</li>
 *   <li>{@code bl} and {@code blr} write the link register, {@code x30}, and {@code ret}
 *       reads it;</li>
 *   <li>SVE: merging predication ({@code p0/m}) keeps the destination's inactive elements,
 *       so it reads the destination; element and predicate counts ({@code incb},
 *       {@code sqdecw}, {@code incp}...) and {@code insr} read it too; {@code ptest} only
 *       reads; a store's governing predicate is read, not stored.</li>
 * </ul>
 * Condition flags are not modelled.
 *
 * <p>An instance reuses its regex {@link Matcher}s from call to call, so it must not be
 * used by more than one thread at a time.
 */
public final class Aarch64RegisterModel implements RegisterModel {

    private static final Pattern REGISTER =
            Pattern.compile("\\b(?:([wx])(\\d{1,2})|[wx]zr|w?sp|([bhsdqvz])(\\d{1,2})|pn?(\\d{1,2}))\\b");

    private static final Set<String> READ_ONLY = Set.of(
            "cmp", "cmn", "tst", "ccmp", "ccmn", "fcmp", "fcmpe", "fccmp", "fccmpe", "cbz", "cbnz", "tbz", "tbnz", "br", "prfm",
            "prfum", "msr", "dc", "ic", "sys", "ptest");
    private static final Set<String> READ_MODIFY_WRITE = Set.of(
            "movk", "bfi", "bfxil",
            "mla", "mls", "fmla", "fmls", "bsl", "bit", "bif", "sli", "sri", "ssra", "usra", "srsra", "ursra",
            "saba", "uaba", "sabal", "sabal2", "uabal", "uabal2", "sadalp", "uadalp", "smlal", "smlal2", "smlsl",
            "smlsl2", "umlal", "umlal2", "umlsl", "umlsl2", "sqdmlal", "sqdmlal2", "sqdmlsl", "sqdmlsl2", "sqrdmlah",
            "sqrdmlsh", "suqadd", "usqadd", "sdot", "udot", "usdot", "sudot", "smmla", "ummla", "usmmla", "fmlal",
            "fmlal2", "fmlsl", "fmlsl2", "fcmla", "bfdot", "bfmmla", "bfmlalb", "bfmlalt", "tbx", "aese", "aesd",
            "sha1c", "sha1p", "sha1m", "sha1su0", "sha1su1", "sha256h", "sha256h2", "sha256su0", "sha256su1",
            "sha512h", "sha512h2", "sha512su0", "sha512su1", "insr");
    private static final Pattern ATOMIC_LOAD = Pattern.compile("ld(add|clr|eor|set|smax|smin|umax|umin)(a|l|al)?[bh]?");
    private static final Pattern ATOMIC_STORE = Pattern.compile("st(add|clr|eor|set|smax|smin|umax|umin)l?[bh]?");
    private static final Pattern SWAP = Pattern.compile("swp(a|l|al)?[bh]?");
    private static final Pattern COMPARE_AND_SWAP = Pattern.compile("cas(a|l|al)?[bh]?");
    private static final Pattern STORE_EXCLUSIVE = Pattern.compile("stl?xr[bh]?");
    // Narrowing into the high half of the destination, keeping the low half.
    private static final Pattern NARROW_HIGH = Pattern.compile(
            "(sq|uq)?xtn2|sqxtun2|r?(add|sub)hn2|(sq|uq)?r?shrn2|sqr?shrun2|b?fcvtx?n2");
    // SVE counts added to or subtracted from the destination.
    private static final Pattern COUNT_UPDATE = Pattern.compile("(sq|uq)?(inc|dec)[bhwdp]");
    private static final Set<String> LOAD_PAIRS = Set.of("ldp", "ldnp", "ldpsw");

    // Reset for each string matched, instead of allocating a Matcher every time.
    private final Matcher register = REGISTER.matcher("");
    private final Matcher atomicLoad = ATOMIC_LOAD.matcher("");
    private final Matcher atomicStore = ATOMIC_STORE.matcher("");
    private final Matcher swap = SWAP.matcher("");
    private final Matcher compareAndSwap = COMPARE_AND_SWAP.matcher("");
    private final Matcher storeExclusive = STORE_EXCLUSIVE.matcher("");
    private final Matcher narrowHigh = NARROW_HIGH.matcher("");
    private final Matcher countUpdate = COUNT_UPDATE.matcher("");

    @Override
    public RegisterUsage usage(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return RegisterUsage.UNKNOWN;
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = split(instruction.operands());
        Set<String> reads = new LinkedHashSet<>();
        Set<String> writes = new LinkedHashSet<>();
        Set<String> stored = new LinkedHashSet<>();
        int memory = memoryOperand(operands);

        switch (mnemonic) {
            case "bl" -> writes.add("x30");
            case "blr" -> {
                registers(operands.get(0), reads);
                writes.add("x30");
            }
            case "ret" -> {
                if (operands.isEmpty()) {
                    reads.add("x30");
                } else {
                    registers(operands.get(0), reads);
                }
            }
            case "mrs" -> registers(operands.get(0), writes);
            default -> {
                if (READ_ONLY.contains(mnemonic)) {
                    operands.forEach(operand -> registers(operand, reads));
                } else if (atomicStore.reset(mnemonic).matches()) {
                    operands.forEach(operand -> registers(operand, reads));
                    registers(operands.get(0), stored);
                } else if (atomicLoad.reset(mnemonic).matches() || swap.reset(mnemonic).matches()) {
                    registers(operands.get(0), reads);
                    registers(operands.get(2), reads);
                    registers(operands.get(1), writes);
                    registers(operands.get(0), stored);
                } else if (compareAndSwap.reset(mnemonic).matches()) {
                    operands.forEach(operand -> registers(operand, reads));
                    registers(operands.get(0), writes);
                    // The new value; a pair (casp) stores the second pair.
                    for (int i = memory / 2; i < memory; i++) {
                        registers(operands.get(i), stored);
                    }
                } else if (storeExclusive.reset(mnemonic).matches()) {
                    registers(operands.get(0), writes);
                    for (int i = 1; i < operands.size(); i++) {
                        registers(operands.get(i), reads);
                        if (i < memory) {
                            registers(operands.get(i), stored);
                        }
                    }
                } else if (mnemonic.startsWith("ld")) {
                    int destinations = LOAD_PAIRS.contains(mnemonic) ? 2 : 1;
                    for (int i = 0; i < operands.size(); i++) {
                        registers(operands.get(i), i < destinations ? writes : reads);
                    }
                    if (lane(operands.get(0)) || merging(operands)) {
                        registers(operands.get(0), reads);
                    }
                } else if (mnemonic.startsWith("st")) {
                    operands.forEach(operand -> registers(operand, reads));
                    // The operands before the address are the data.
                    for (int i = 0; i < memory; i++) {
                        // Not an SVE store's governing predicate ("st1w { z0.s }, p0, [x0]").
                        if (i == 0 || !operands.get(i).startsWith("p")) {
                            registers(operands.get(i), stored);
                        }
                    }
                } else if (!mnemonic.equals("b") && !mnemonic.startsWith("b.") && !operands.isEmpty()) {
                    // b, b.cond, and anything without operands (hints, barriers) use none.
                    registers(operands.get(0), writes);
                    if (READ_MODIFY_WRITE.contains(mnemonic) || narrowHigh.reset(mnemonic).matches()
                            || lane(operands.get(0)) || countUpdate.reset(mnemonic).matches() || merging(operands)) {
                        registers(operands.get(0), reads);
                    }
                    for (int i = 1; i < operands.size(); i++) {
                        registers(operands.get(i), reads);
                    }
                }
            }
        }
        if (memory >= 0 && writesBack(operands, memory)) {
            registers(baseRegister(operands.get(memory)), writes);
        }
        return new RegisterUsage(reads, writes, stored, true);
    }

    // Pre-indexed ([xn, #imm]!) or post-indexed ([xn], #imm or [xn], xm) addressing updates
    // the base: nothing else follows a memory operand.
    private static boolean writesBack(List<String> operands, int memory) {
        return operands.get(memory).endsWith("!") || memory + 1 < operands.size();
    }

    // SVE merging predication: inactive elements of the destination are kept.
    private static boolean merging(List<String> operands) {
        for (String operand : operands) {
            if (operand.endsWith("/m")) {
                return true;
            }
        }
        return false;
    }

    // A single lane of a vector register: "v0.s[1]", "{ v0.s, v1.s }[1]".
    private static boolean lane(String operand) {
        return operand.endsWith("]") && !operand.startsWith("[");
    }

    private static int memoryOperand(List<String> operands) {
        for (int i = 0; i < operands.size(); i++) {
            if (operands.get(i).startsWith("[")) {
                return i;
            }
        }
        return -1;
    }

    private static String baseRegister(String memory) {
        int end = memory.indexOf(',');
        return memory.substring(1, end >= 0 ? end : memory.indexOf(']'));
    }

    // Splits at commas outside brackets: "x0, [x1, #0x8]!" is two operands.
    static List<String> split(String operands) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < operands.length(); i++) {
            char c = operands.charAt(i);
            if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                result.add(operands.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (start < operands.length()) {
            result.add(operands.substring(start).trim());
        }
        return result;
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        Set<String> addresses = new LinkedHashSet<>();
        if (instruction.isDecoded()) {
            Matcher memory = MEMORY_OPERAND.matcher(instruction.operands());
            while (memory.find()) {
                registers(memory.group(1), addresses);
            }
        }
        return addresses;
    }

    private static final Pattern MEMORY_OPERAND = Pattern.compile("\\[([^\\]]*)\\]");

    private static final Set<String> PAIRS = Set.of("ldp", "ldnp", "ldpsw", "stp", "stnp", "ldxp", "ldaxp", "stxp",
            "stlxp", "casp", "caspa", "caspl", "caspal");
    // An index register's shift or extension: "lsl #3", "sxtw #2", "uxtw".
    private static final Pattern EXTEND = Pattern.compile("(?:lsl|[su]xt[wx]) #(\\d)|[su]xt[wx]");
    private static final Pattern IMMEDIATE = Pattern.compile("#(-?0x[0-9a-f]+|-?\\d+)");

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return List.of();
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = split(instruction.operands());
        int memory = memoryOperand(operands);
        if (memory < 0 || mnemonic.startsWith("prf")) {
            return List.of();
        }
        boolean loads;
        boolean stores;
        // The first register holding data, and how many do.
        int data = 0;
        if (atomicStore.reset(mnemonic).matches() || atomicLoad.reset(mnemonic).matches()
                || swap.reset(mnemonic).matches() || compareAndSwap.reset(mnemonic).matches()) {
            loads = true;
            stores = true;
        } else if (storeExclusive.reset(mnemonic).matches() || mnemonic.startsWith("stlxp") || mnemonic.startsWith("stxp")) {
            loads = false;
            stores = true;
            data = 1;
        } else if (mnemonic.startsWith("ld")) {
            loads = true;
            stores = false;
        } else if (mnemonic.startsWith("st")) {
            loads = false;
            stores = true;
        } else {
            return List.of();
        }
        Address address = address(operands.get(memory), memory + 1 < operands.size());
        int size = address == null || data >= memory ? 0 : size(mnemonic, operands.get(data));
        if (PAIRS.contains(mnemonic)) {
            size *= 2;
        }
        if (address == null) {
            address = new Address(null, null, 1, 0);
            size = 0;
        }
        return List.of(new MemoryAccess(address, size, loads, stores));
    }

    // The address of a memory operand, "[x13, #0x10]"; a post-indexed one's ("[x1], #0x8")
    // is the base itself. Null for a vector-length multiple ("[x0, #1, mul vl]") or a vector
    // base or index (SVE gathers).
    private Address address(String operand, boolean postIndexed) {
        int close = operand.indexOf(']');
        String[] parts = operand.substring(1, close).split(", ");
        String base = canonical(parts[0]);
        if (base == null || base.startsWith("v") || operand.contains("mul vl")) {
            return null;
        }
        if (parts.length == 1) {
            return Address.of(base, 0);
        }
        Matcher immediate = IMMEDIATE.matcher(parts[1]);
        if (immediate.matches()) {
            return Address.of(base, postIndexed ? 0 : Long.decode(immediate.group(1)));
        }
        String index = canonical(parts[1]);
        if (index == null || index.startsWith("v")) {
            return null;
        }
        int scale = 1;
        if (parts.length > 2) {
            Matcher extend = EXTEND.matcher(parts[2]);
            if (!extend.matches()) {
                return null;
            }
            scale = extend.group(1) == null ? 1 : 1 << Integer.parseInt(extend.group(1));
        }
        return new Address(base, index, scale, 0);
    }

    // The bytes one register of a load or store moves: from the mnemonic's size suffix,
    // else the register's width. 0 for vectors and structures, whose length varies.
    private static int size(String mnemonic, String register) {
        if (register.isEmpty() || "{vzp".indexOf(register.charAt(0)) >= 0) {
            return 0;
        }
        if (mnemonic.endsWith("sw")) {
            return 4;
        }
        if (mnemonic.endsWith("b")) {
            return 1;
        }
        if (mnemonic.endsWith("h")) {
            return 2;
        }
        return switch (register.charAt(0)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return Optional.empty();
        }
        String mnemonic = instruction.mnemonic();
        List<String> operands = split(instruction.operands());
        if (operands.size() < 2 || !isAddressRegister(operands.get(0)) || !isAddressRegister(operands.get(1))) {
            return Optional.empty();
        }
        String destination = canonical(operands.get(0));
        String base = canonical(operands.get(1));
        if (mnemonic.equals("mov") && operands.size() == 2) {
            return Optional.of(Map.entry(destination, Address.of(base, 0)));
        }
        if ((!mnemonic.equals("add") && !mnemonic.equals("sub")) || operands.size() < 3) {
            return Optional.empty();
        }
        Matcher immediate = IMMEDIATE.matcher(operands.get(2));
        if (immediate.matches()) {
            long value = Long.decode(immediate.group(1));
            if (operands.size() == 4) {
                if (!operands.get(3).equals("lsl #12")) {
                    return Optional.empty();
                }
                value <<= 12;
            }
            return Optional.of(Map.entry(destination, Address.of(base, mnemonic.equals("sub") ? -value : value)));
        }
        String index = canonical(operands.get(2));
        if (!mnemonic.equals("add") || index == null || index.startsWith("v") || index.startsWith("p")) {
            return Optional.empty();
        }
        int scale = 1;
        if (operands.size() == 4) {
            Matcher extend = EXTEND.matcher(operands.get(3));
            if (!extend.matches()) {
                return Optional.empty();
            }
            scale = extend.group(1) == null ? 1 : 1 << Integer.parseInt(extend.group(1));
        } else if (operands.get(2).startsWith("w")) {
            return Optional.empty();
        }
        return Optional.of(Map.entry(destination, new Address(base, index, scale, 0)));
    }

    // A 64-bit general register or the stack pointer: what an address is held in.
    private static boolean isAddressRegister(String operand) {
        return operand.equals("sp") || operand.matches("x\\d{1,2}");
    }

    @Override
    public Optional<String> stackPointer() {
        return Optional.of("sp");
    }

    // The canonical name of one register as written, or null.
    private String canonical(String operand) {
        Matcher matcher = register.reset(operand.trim());
        return matcher.matches() ? canonical(matcher) : null;
    }

    // Adds the canonical names of the registers in `operand` to `into`.
    private void registers(String operand, Set<String> into) {
        Matcher matcher = register.reset(operand);
        while (matcher.find()) {
            String name = canonical(matcher);
            if (name != null) {
                into.add(name);
            }
        }
    }

    private static String canonical(Matcher matcher) {
        if (matcher.group(2) != null) {
            int number = Integer.parseInt(matcher.group(2));
            return number <= 30 ? "x" + number : null;
        }
        if (matcher.group(4) != null) {
            int number = Integer.parseInt(matcher.group(4));
            return number <= 31 ? "v" + number : null;
        }
        if (matcher.group(5) != null) {
            int number = Integer.parseInt(matcher.group(5));
            return number <= 15 ? "p" + number : null;
        }
        String text = matcher.group();
        return text.endsWith("sp") ? "sp" : null;
    }
}
