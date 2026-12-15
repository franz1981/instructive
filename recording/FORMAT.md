# Instructive Report Format

Draft, 2026-12-03. Implemented by the `recording` module (`RecordingWriter`, `RecordingReader`) and the agent's `Recorder`.

## Purpose and scope

The report is one binary file that carries what the offline tools need to reproduce a profile without a live JVM: the JVM and OS it came from, and each hot method's record, name, machine code bytes and non-zero instruction counters. The agent only copies what it already holds; **no disassembly or analysis runs in-process.**

**In scope**

- A header describing the JVM and OS: versions and GC configuration in particular.
- Compiled methods with at least one sample, stored almost exactly as their in-memory `CompiledMethod` record, every integer varint-encoded.
- A dictionary at the start of the recording holding the strings of sampled methods only, as null-terminated UTF-8; method records refer to them by code.
- Per-PC counters inline with each method, non-zero ones only, as varint (offset, count) pairs.
- Raw machine code bytes, so the tools can disassemble offline.

**Out of scope:** disassembly, analysis findings (the `analyse` rules run on the file offline), stack traces, allocation profiles.

**Why not JFR:** JFR is built for small scalar fields and strings. Code bytes would be a byte-array field that `jfr` tooling can neither print usefully nor read cheaply, and its event model has no natural place for a sparse counter map per method.

## Requirements

The agent's work is limited to copying and encoding; everything that interprets the data happens in the tools.

| ID | Requirement | Why |
| --- | --- | --- |
| R1 | No disassembly or analysis in the agent | Keeps the profiled JVM's overhead to copying bytes |
| R2 | A header section with JVM and OS versions and GC configuration | The code C2 emits depends on them (barriers, TLAB offsets, vectorisation) |
| R3 | Methods stored as their in-memory record, field for field, every integer varint-encoded | One mapping to keep in sync with `CompiledMethod`; small values cost one byte |
| R4 | Only methods with samples are recorded | Most compiled methods are never sampled (2.6-6% are, in a 30 s `javac` run) |
| R5 | A dictionary section at the start of the recording, holding only the strings of recorded methods, as null-terminated UTF-8 | Each name is written once; the agent's dictionaries also hold every unsampled method's names |
| R6 | Method records refer to strings by dictionary code | Codes are small varints; the reader decodes them with the dictionary |
| R7 | Counters inline with their method, non-zero only, as varint (offset, count) pairs, offset first | Most counters are zero; a method reads in one pass |
| R8 | Written off the signal path, from Java, using the `InstructionProfile` flyweight and `snapshot()` | The handler must stay async-signal-safe |
| R9 | Versioned, with unknown sections skippable | Record types and header fields will grow |

## Container and framing

A file is a magic number, a version and the header and dictionary sections, followed by a sequence of chunks, one per reset window; each chunk holds that window's hot method records. Every integer is a varint, so byte order never arises: the only bytes not encoded as varints are the magic, string bytes and machine code.

```
file    | magic, version | HEADER | DICTIONARY | STUBS | CHUNK (window 1) | CHUNK (window 2) | ...
chunk   | window start, end | 5 kind counts | method count | method record | method record | ...
method  | 7 varint fields | 3 name codes | flags | counters: (offset, count)... | code (first time only)
```

**File:** `INSTRUCT` (8 bytes), `varint major`, `varint minor`, then sections until end of file.

**Section:** `u8 type`, `varint length`, then `length` bytes of payload. The writer always writes `length` in 5 bytes, padded with continuation bits (`0x80` on all but the last byte), because it encodes the payload straight into the file and only knows its length afterwards; 5 bytes describe up to 32 GiB. Readers decode it like any other varint. A reader skips any type it doesn't know using `length`. Types 0x01-0x7F are reserved for this spec, 0x80-0xFF for experiments.

| Type | Section | Written |
| --- | --- | --- |
| 0x01 | HEADER | Once, first after the version |
| 0x02 | DICTIONARY | Once, after the header and before any chunk |
| 0x03 | CHUNK | Once per reset window |
| 0x04 | STUBS | Since 1.3. At most once, after the dictionary and before any chunk; absent if no stubs are known |

**Writing a recording:** the dictionary comes first but must hold every string the chunks use. The writer encodes each window's chunk into the memory-mapped file as the window ends, from the start of the file, keeping only the dictionary and the set of compilations whose code it has written in memory. When the recording ends it moves the chunks up to make room, writes the magic, version, header and dictionary before them, and truncates the file to its length. Until then the file isn't a readable recording. A truncated file is detected by a section whose `length` runs past end of file.

**Files when profiling continuously:** the agent writes each epoch (the window between two resets) to a file of its own, so each holds one chunk and is a complete recording, with its own dictionary and the code of every method in it. The epoch's number, counting from 0, is appended to the recording's name before its extension: `profile.rec` gives `profile-0.rec`, `profile-1.rec`, ... Files are only ever created, never overwritten or appended to; a number whose file already exists is skipped. A crash loses only the unfinished epoch's file.

## Records

Four section types: one HEADER describing where the profile came from, one DICTIONARY of the strings the recorded methods use, the STUBS HotSpot generated, then a CHUNK per window holding method records laid out like `CompiledMethod`. Fields are listed in the order they are written; `varint` is unsigned LEB128, `zigzag` a signed value zigzag-mapped then LEB128, `string` null-terminated UTF-8.

**HEADER**

| Field | Type | Notes |
| --- | --- | --- |
| created | varint | Epoch nanoseconds |
| os name, os version, os arch | string ×3 | `os.name`, `os.version`, `os.arch` |
| libc | string | `glibc 2.35`, `musl 1.2.5`, or empty on macOS |
| cpu count | varint | Available processors |
| vm name, vm vendor, vm version | string ×3 | `java.vm.name`, `java.vm.vendor`, `java.vm.version` (full build) |
| java feature version | varint | 17, 21, 25 |
| gc | string | Collector in use: `G1`, `Parallel`, `Serial`, `Z`, `Shenandoah` |
| max heap | varint | Bytes |
| instruction size shift | varint | log2 of instruction alignment, the agent's `pc_shift`: 2 on AArch64 (4-byte instructions), 0 on x86-64. Counter offsets are counted in units of `1 << shift` bytes |
| flag count | varint | Then that many (name, value) string pairs |
| cpu | string | Since 1.1. The CPU's identification, naming its microarchitecture: `x86 <vendor> <family> <model> <stepping>` (CPUID's, decimal: `x86 GenuineIntel 6 106 6`), `arm <implementer>:<part>` (the MIDR's, hex as `/proc/cpuinfo` prints them, each kind of core once, comma-separated: `arm 0x41:0xd0c`), `translated` for x86-64 code translated to another architecture (Rosetta 2, qemu), or empty if unknown |
| cpu name | string | Since 1.1. The model name: `AMD EPYC 7763 64-Core Processor`, `Apple M2`, or empty if unknown (Linux on AArch64 usually has none) |

**Flags** always include the ones that change the code C2 emits, default or not: `UseCondCardMark`, `G1HeapRegionSize`, `UseCompressedOops`, `UseCompressedClassPointers`, `ObjectAlignmentInBytes`, `UseTLAB`, `UseSuperWord`, `DoEscapeAnalysis`, `UseLSE`, `UseSVE`, `UseAVX`, `UseVectorizedHashCodeIntrinsic`, `TieredCompilation`. After them come every other flag whose origin isn't `DEFAULT` (from `HotSpotDiagnosticMXBean`). The bean can't list every flag, so the agent checks those named by `-XX` arguments and the writeable ones it lists: a flag set ergonomically is only recorded if it is in the list above.

**DICTIONARY**

| Field | Type | Notes |
| --- | --- | --- |
| string count | varint | Then that many strings |
| strings | string ×count | The string with code `n` is the `n`th, from 0 |

The dictionary holds the class signatures, method names and method signatures of recorded methods only, each distinct string once, in one code space. Its codes are the file's own, dense from 0, not the agent's `StringDictionary` codes: those cover every compiled method's strings (and would need up to 3 bytes each), while a recording's few hundred or thousand strings take 1-2. The writer assigns them as it first meets each string while collecting the windows' methods.

**STUBS**

| Field | Type | Notes |
| --- | --- | --- |
| stub count | varint | Then that many stubs, sorted by address |
| address | varint | The stub's first instruction, as the distance from the previous stub's (the first's from 0) |
| length | varint | Bytes of code |
| name | string | HotSpot's name for it, `jint_disjoint_arraycopy` |

Every StubRoutines stub the agent knew when the recording was finished, whether sampled or not: a sampled stub blob record's samples at a stub's addresses are that stub's. Names are inline rather than in the dictionary: they are few (115 on JDK 25), and each is used once.

**CHUNK**

| Field | Type | Notes |
| --- | --- | --- |
| window start, window end | varint ×2 | Epoch nanoseconds; the times `resetCounts()` ran |
| kind counts | varint ×5 | `COMPILED`, `INTERPRETED`, `STUB`, `NATIVE`, `UNKNOWN` |
| method count | varint | Then that many method records |
| stub call count | varint | Since 1.3. Then that many stub calls, after the method records |
| unlinked stub samples | varint | Since 1.3, after the stub calls. Samples in StubRoutines whose compiled caller the agent couldn't find, counted in `STUB` and attributed to nothing else |

**Method record** keeps `CompiledMethod`'s field order. Only methods with at least one sample in the window are recorded (`count` > 0). Fields that only mean something inside the agent (`generation`, `state`, the `jmethodID`, `counter_offset`) are dropped; the three dictionary codes are kept, translated into the file's dictionary. `pc_shift` is the same for every method on one architecture, so it is written once, as the header's instruction size shift.

**Stub blobs:** HotSpot's StubRoutines, its intrinsics (`jint_disjoint_arraycopy`, `large_arrays_hashcode_int`, `string_indexof_linear_ll`...), are packed into a few code blobs, which are recorded as methods: class signature `StubRoutines` (no JVM class signature has that form), the blob's name as method name (`finalstubs` for `StubRoutines (finalstubs)`), an empty signature, `comp_level` -1, and as `compile_id` the number of stubs the agent knew in the record's code. A blob over 65535 bytes of code is several records, each after the first starting on a code heap segment boundary. Blobs are never freed, but HotSpot can add stubs to one after its code was first recorded, which raises the count, so the code is written again. A stub is only ever seen through the compiled call that reached it: a blob's record holds exactly the samples of the window's stub calls, which are also counted at the call in the caller's record and in the window's `COMPILED` kind count. A sample in a stub whose caller the agent couldn't find is in no record and no stub call, only in `STUB` and the window's unlinked stub samples. The STUBS section names the stubs at their addresses.

| In memory | Written as | Notes |
| --- | --- | --- |
| `profile_length` | varint | Bytes covered by counters |
| `code_begin` | varint | Address |
| `count` | varint | Total samples this window, at least 1 |
| `compile_id` | zigzag | |
| `header_offset` | varint | |
| `code_size` | varint | |
| `comp_level` | zigzag | |
| `class_code` | varint | Dictionary code of the class signature, `Ljava/lang/String;` |
| `name_code` | varint | Dictionary code of the method name |
| `signature_code` | varint | Dictionary code of the method signature, `(I)V` |
| `counter_offset` | varint flags | Bit 0: counts missing (arena full); bit 1: code bytes follow |
| counters | varint, then pairs | Non-zero counters: count of pairs, then `varint offset`, `varint count` for each, each offset the distance from the previous pair's PC (the first from the start of the code), in bytes shifted right by the header's instruction size shift |
| code | `code_size` bytes | Present only if flag bit 1 is set |
| `interpreter_call` | varint | Since 1.2. A call that went into the interpreter this window: 1 + its offset from `code_begin`, shifted right by the header's instruction size shift like counter offsets; 0 if none was seen |

**Interpreter calls:** a sample in a C2I adapter, the code a compiled call goes through when its callee has no compiled code, is counted at the calling instruction, as one in a vtable or itable stub is, and the agent marks that call. The agent keeps one call per method, the last seen, so a method with several shows one per window. A reader of an earlier version sees none.

**Stub call** (since 1.3): samples in a stub linked to the compiled call that reached it, found by the agent from the return addresses on the stack. Calls are written in ascending order of (`call`, `compile_id`, `stub_pc`, `via`), each unique.

| Field | Type | Notes |
| --- | --- | --- |
| `call` | varint | The call's address: its first byte on AArch64, its last on x86-64 (where calls into stubs are 5 bytes direct or 3 through a register, and the agent can't read the caller's code to tell). Written as the distance from the previous stub call's `call` (the first from 0) |
| `compile_id` | zigzag | The calling compilation's, matching its method record |
| `stub_pc` | zigzag | Where the sample landed, in a stub blob's code. Written as the difference from the previous stub call's `stub_pc` when `call` is the same, else from 0 |
| `via` | zigzag | The call, in the stub `call` entered, that led on towards `stub_pc` (`jint_disjoint_arraycopy`'s call of `copy_byte_f`), written like `call`, as the difference from `stub_pc`; 0 for none: the PC is in the stub `call` entered, or the agent didn't see one |
| count | varint | Samples, at least 1 |

**Via:** the agent knows the compiled call from the return addresses on the stack, and `via` is the last one before it that was in a stub blob. A stub may call the same stub from two places, and the copies a reader splices in at each are told apart only by `via`. The link register can be stale (a stub that has returned from a call it made still holds that call's return address), so a `via` may name a call that doesn't lead to `stub_pc`'s stub: readers then ignore it.

The same samples are counted at the call in the caller's method record (whose total covers them) and at `stub_pc` in the blob's record, so a reader can attribute an intrinsic's cost to the user's code and see, per call site, where in the stubs it went. A blob's record holds nothing else: a reader shows stubs only through their callers.

**Counter offsets are deltas, counted in instructions where instructions are aligned.** Pairs are written in ascending PC order; each offset is the distance from the previous pair's PC (the first from `code_begin`), shifted right by the header's instruction size shift. The shift loses nothing: on AArch64 every PC is 4-byte aligned, so the low 2 bits are always zero. PCs at `+0x40`, `+0x44`, `+0x4c` and `+0x1a0` are written as `0x10`, `0x1`, `0x2`, `0x55` on AArch64 (shift 2), and on x86-64 (shift 0) as the byte distances. A reader rebuilds the profile by streaming the pairs, summing the offsets and shifting the sum left: `pc = code_begin + (sum << shift)`.

On AArch64 the shift lets a one-byte varint (up to 127) reach 127 instructions ahead instead of 31, and a two-byte one covers a whole 64 KiB method. Hot PCs cluster in loops, so nearly every offset is one byte: a method with 4,000 instructions and 50 hot PCs costs about 50 × 2 bytes (one for the offset, about one for the count), against 8,000 bytes dense. Zero counters are never written.

**Code bytes** are written the first time a method (compile id and `code_begin`) appears in the file; later chunks clear bit 1 and the reader takes them from the earlier record. A method unloaded before the writer copied its code never sets bit 1.

## Encoding details

Every integer is a varint, every string null-terminated UTF-8; nothing is aligned or padded, so the file is read sequentially.

- **Varint:** unsigned LEB128, 7 bits per byte, low bits first, high bit set on every byte but the last. Values up to 127 take one byte, a 64-bit address at most 10 (usually 6).
- **Zigzag:** signed fields map `n` to `(n << 1) ^ (n >> 63)` before LEB128, so -1 takes one byte rather than ten.
- **Strings:** only in the HEADER and the DICTIONARY. JVMTI hands out modified UTF-8; the writer converts it to standard UTF-8 (supplementary characters as 4-byte sequences, U+0000 never written) and appends one zero byte.
- **Missing names:** a string the agent couldn't intern (`NO_CODE`) is the empty string in the dictionary, so a method record always carries a valid code.
- **Timestamps:** epoch nanoseconds as varints.
- **Compression:** none. Code bytes are stored raw, exactly as copied from the code heap. On recorded listings, an instruction dictionary saved 22% on AArch64 and 9% on x86-64, and compressing each method alone 11-20%; only compressing all code together paid (52-61%), which a user can get by compressing the finished file.

## Compatibility and extensibility

Readers accept a file with the same major version and a minor version no newer than their own, and skip section types they don't recognise; writers bump the minor version for additions and the major version for anything else. A reader can't accept a newer minor version: records have no length prefix, so it can't skip fields appended to them.

| Version | Change |
| --- | --- |
| 1.0 | First version |
| 1.1 | HEADER ends with `cpu` and `cpu name`; a 1.0 file reads as an unknown CPU |
| 1.2 | Method records end with `interpreter_call`; an earlier file reads as having none |
| 1.3 | The STUBS section, stub blobs among the methods, and stub calls and unlinked stub samples at the end of each CHUNK; an earlier file reads as having no stubs, no stub calls and no unlinked stub samples |

- **Minor (additive):** new section types; new header flags (they are name/value pairs); new fields appended at the end of a record. Records have no length prefix of their own, so the file's minor version tells the reader which appended fields each record has.
- **Major (breaking):** reordering, removing or changing the type of a field; changing the varint or string encoding.
- **Following the agent:** when `CompiledMethod` gains a field the tools need, it is appended to the method record in a minor version, rather than inserted at its in-memory position.

## Open questions

- [ ] Should sampled methods be limited further, to the top k by total (`forEachHottestMethod`) or those above a share of the window's samples, to bound the recording's size?
- [ ] Should the bytecode-index map from `CompiledMethodLoad` be captured, so tools can map hot PCs back to source lines?
- [ ] Should old epoch files be deleted or rolled up? A long-running process writes one file per reset period, forever.
