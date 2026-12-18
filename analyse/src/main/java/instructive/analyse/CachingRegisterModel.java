package instructive.analyse;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * A register model that remembers what it said about each instruction, by identity, so a
 * method's graphs and rules parse each instruction's operands once between them. Meant to
 * live as long as one method's {@link MethodGraphs}; not thread-safe.
 */
final class CachingRegisterModel implements RegisterModel {

    private final RegisterModel model;
    private final Map<Instruction, RegisterUsage> usage = new IdentityHashMap<>();
    private final Map<Instruction, Set<String>> addresses = new IdentityHashMap<>();
    private final Map<Instruction, List<MemoryAccess>> memoryAccesses = new IdentityHashMap<>();
    private final Map<Instruction, Optional<Map.Entry<String, Address>>> computedAddress = new IdentityHashMap<>();

    private CachingRegisterModel(RegisterModel model) {
        this.model = model;
    }

    /** {@code model} with a cache of its own, or null for null. */
    static RegisterModel of(RegisterModel model) {
        if (model == null || model instanceof CachingRegisterModel) {
            return model;
        }
        return new CachingRegisterModel(model);
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        return cached(usage, instruction, model::usage);
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        return cached(addresses, instruction, model::addresses);
    }

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        return cached(memoryAccesses, instruction, model::memoryAccesses);
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        return cached(computedAddress, instruction, model::computedAddress);
    }

    @Override
    public Optional<String> stackPointer() {
        return model.stackPointer();
    }

    private static <T> T cached(Map<Instruction, T> cache, Instruction instruction, Function<Instruction, T> compute) {
        T value = cache.get(instruction);
        if (value == null) {
            value = compute.apply(instruction);
            cache.put(instruction, value);
        }
        return value;
    }
}
