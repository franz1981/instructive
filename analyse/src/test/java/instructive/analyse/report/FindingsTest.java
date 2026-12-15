package instructive.analyse.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.ControlFlowGraph;
import instructive.analyse.IssueSchedule;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every rule's findings name the instructions they implicate, and the Gantt chart shades
 * them: run over every recorded listing of both architectures.
 */
class FindingsTest {
    private static final long BASE = 0x7f0000000000L;

    @Test
    void everyRuleImplicatesInstructionsTheChartShades() throws IOException, URISyntaxException {
        Set<String> found = new TreeSet<>();
        int charts = 0;
        for (String arch : List.of("aarch64", "x86_64")) {
            Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
            int shift = arch.equals("aarch64") ? 2 : 0;
            Analysis analysis = Analysis.of(new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                    "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, shift, List.of()));
            for (String listing : listings(arch)) {
                MethodRecord method = MainTest.method(arch, disassembler, listing, "LListing;", "run", "()V", 1, BASE,
                        1, index -> true);
                if (method == null) {
                    continue;
                }
                List<Instruction> code = disassembler.decodeAll(method.code(), BASE);
                Set<Long> starts = code.stream().map(Instruction::address).collect(Collectors.toSet());
                List<Analysis.Finding> findings = analysis.apply(method);
                for (Analysis.Finding finding : findings) {
                    found.add(finding.rule());
                    String where = arch + " " + listing + ": " + finding.rule() + " " + finding.summary();
                    assertFalse(finding.addresses().isEmpty(), where);
                    assertTrue(starts.containsAll(finding.addresses()), where);
                    assertEquals(finding.addresses().stream().distinct().sorted().toList(), finding.addresses(), where);
                }
                if (findings.isEmpty()) {
                    continue;
                }
                ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
                long[] samples = code.stream().mapToLong(Analysis.everyByte(method, BASE)).toArray();
                IssueSchedule schedule = IssueSchedule.ofHottestRegion(controlFlow, analysis.registers(),
                        analysis.branches(), analysis.microarchitecture().costs(), samples);
                String html = new GanttChart(schedule, analysis.microarchitecture(), BASE, "run", "listing")
                        .withFindings(findings, 0, Main.MINOR_PERCENT).html();
                charts++;
                Set<Long> drawn = new HashSet<>();
                for (IssueSchedule.Row row : schedule.rows()) {
                    drawn.add(code.get(row.instruction()).address());
                }
                // Each finding is listed, with its rule's explanation; those with an
                // instruction in the chart in order, each shading its rows.
                int k = 0;
                for (Analysis.Finding finding : findings) {
                    String where = arch + " " + listing + ": " + finding.rule();
                    assertTrue(html.contains("<span class=\"rule\">" + finding.rule() + "</span>"), where);
                    assertTrue(html.contains(escape(Analysis.RULES.get(finding.rule()))), where);
                    if (finding.addresses().stream().anyMatch(drawn::contains)) {
                        long rows = finding.addresses().stream().filter(drawn::contains).count();
                        assertTrue(html.contains("<div class=\"finding\" data-k=\"" + k + "\">"), where);
                        assertTrue(count(html, "<rect class=\"mark f" + k + "\" data-k=\"" + k + "\" ") >= rows, where);
                        // Its key in the rules column, whose tooltip starts with the rule's name.
                        assertTrue(html.contains("<rect class=\"key f" + k + "\" data-k=\"" + k + "\" "), where);
                        assertTrue(html.contains("<title>" + finding.rule() + "\n"), where);
                        assertTrue(count(html, "<rect class=\"band f" + k + "\" ") >= rows, where);
                        k++;
                    }
                }
                assertEquals(k > 0, html.contains("<script>"), arch + " " + listing);
                // The list is below the chart, so the chart starts at the same place however many there are.
                assertTrue(html.indexOf("<h2>Findings</h2>") > html.indexOf("</svg>\n</div>"), arch + " " + listing);
                assertEquals(k > 0, html.contains(">rules</text>"), arch + " " + listing);
                if (k < findings.size()) {
                    assertTrue(html.contains(" elsewhere in the method, not in this chart</summary>"),
                            arch + " " + listing);
                }
            }
        }
        assertEquals(new TreeSet<>(Analysis.RULES.keySet()), found, "rules found in the listings");
        assertTrue(charts > 50, "charts drawn: " + charts);
    }

    @Test
    void saysWhenFindingsAreLeftOutOrNoneIsInTheChart() throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture("aarch64").orElseThrow();
        Analysis analysis = Analysis.forArchitecture("aarch64");
        MethodRecord method = MainTest.method("aarch64", disassembler, "linked-list-sum.tsv", "LChase;", "sum",
                "(Ljava/util/List;)I", 1, BASE, 1, index -> true);
        List<Instruction> code = disassembler.decodeAll(method.code(), BASE);
        IssueSchedule schedule = IssueSchedule.ofHottestRegion(ControlFlowGraph.of(code), analysis.registers(),
                analysis.branches(), analysis.microarchitecture().costs(),
                code.stream().mapToLong(Analysis.everyByte(method, BASE)).toArray());
        // A finding of instructions outside the chart.
        Analysis.Finding elsewhere = new Analysis.Finding("FailedCheck", 1, "somewhere else", List.of(BASE - 4));
        String html = new GanttChart(schedule, BASE, "sum", "listing").withFindings(List.of(elsewhere), 3, 1).html();
        assertTrue(html.contains("No finding implicates an instruction in this chart."), html);
        assertTrue(html.contains("1 finding elsewhere in the method, not in this chart"), html);
        assertTrue(html.contains("3 findings covering under 1% of the method's samples not shown"), html);
        assertFalse(html.contains("class=\"band"), html);
        assertFalse(html.contains("<script>"), html);
        // Without findings, nothing is said.
        String none = new GanttChart(schedule, BASE, "sum", "listing").html();
        assertFalse(none.contains("<h2>Findings</h2>"), none);
    }

    private static List<String> listings(String arch) throws IOException, URISyntaxException {
        // Through a listing both directories have: the directory alone can resolve to the main
        // resources' instructive/analyse (the cost tables), which has no listings.
        String directory = "/instructive/analyse/" + (arch.equals("aarch64") ? "" : "x86/");
        Path path = Path.of(FindingsTest.class.getResource(directory + "hash-code.tsv").toURI()).getParent();
        try (Stream<Path> files = Files.list(path)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".tsv")).sorted()
                    .toList();
        }
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
            count++;
        }
        return count;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
