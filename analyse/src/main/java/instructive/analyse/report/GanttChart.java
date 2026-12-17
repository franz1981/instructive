package instructive.analyse.report;

import instructive.analyse.ControlFlowGraph;
import instructive.analyse.InstructionCosts;
import instructive.analyse.InstructionRoles;
import instructive.analyse.IssueSchedule;
import instructive.analyse.SplicedCode;
import instructive.analyse.Microarchitecture;
import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Draws an {@link IssueSchedule} as a Gantt chart in a self-contained HTML page: one row per
 * instruction, in path order, top left to bottom right; each bar starts at the cycle the
 * instruction starts in and is as wide as its latency (an x86 instruction with a folded load
 * has a lighter, dashed bar for the load before it), on a grid of cycles; its height is
 * the 64-bit elements its widest register holds (1 for scalars, 2 for 128-bit vectors, 4
 * for ymm, 8 for zmm); its colour is a heat scale of its samples. Basic blocks are outlined
 * in bold, each arm of a branch in a fine dotted box (grey when the samples say it wasn't
 * taken), and back-edges are arrows to the row they return to.
 */
public final class GanttChart {
    private static final int CYCLE_WIDTH = 26;
    private static final int LANE_HEIGHT = 15;
    private static final int ROW_GAP = 3;
    private static final int BLOCK_GAP = 7;
    private static final int ARM_HEADER = 20;
    private static final int AXIS_HEIGHT = 36;
    private static final double CHAR_WIDTH = 7.0;
    private static final double BAR_CHAR_WIDTH = 6.4;
    private static final int ARM_PADDING = 6;
    private static final int LINK_LANE = 7;
    private static final String FONT = "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace";

    // A heat scale, light to dark (ColorBrewer OrRd).
    private static final String[] HEAT = {"#fee8c8", "#fdd49e", "#fdbb84", "#fc8d59", "#ef6548", "#d7301f", "#990000"};
    private static final String UNSAMPLED = "#ffffff";
    private static final String GREYED = "#d9d9d9";
    private static final String INK = "#1a1a1a";
    private static final String MUTED = "#6b6b6b";
    private static final String DEPENDENCY = "#5a5a5a";
    private static final String ROLE = "#2f5f8f";
    // The warning paragraphs' amber, for the icon on a call into the interpreter.
    private static final String WARNING = "#b25e00";
    // Findings' colours: categorical, away from the heat scale's oranges and reds.
    private static final String[] FINDING = {"#4e79a7", "#59a14f", "#b07aa1", "#76b7b2", "#9c755f", "#edc948",
            "#ff9da7", "#8c8c8c"};
    private static final int MARK_WIDTH = 7;
    private static final int MARK_STEP = 10;

    private final IssueSchedule schedule;
    private final Microarchitecture core;
    private final Analysis.SveVectorLength sve;
    private final long base;
    private final String title;
    private final String subtitle;
    private InstructionRoles roles;
    private List<Analysis.Finding> findings = List.of();
    private int minorFindings;
    private int minorPercent;
    private String ipcWithheld;
    private long interpreterCall = -1;
    private SplicedCode spliced;
    // Rows of stub code spliced in, tinted behind their text.
    private static final String SPLICED = "#eef3f8";
    // The boxes around spliced stubs and their labels.
    private static final String SPLICE_BOX = "#3f6f9f";
    // A spliced stub without samples, like an arm not taken.
    private static final String UNSAMPLED_SPLICE = "#a8a8a8";
    private static final int SPLICE_PADDING = 3;
    private static final double SPLICE_CHAR_WIDTH = 6.4;

    /**
     * A stub spliced in at a call, as charted: rows {@code firstRow} to {@code lastRow}, from
     * its call (when that is in the chart) through its copy and any copies spliced into it.
     */
    private record SpliceBox(int splice, int firstRow, int lastRow, long samples, int depth) {}

    /**
     * @param schedule what to draw
     * @param base     the address offsets are counted from: the method's first instruction
     * @param title    the method's name
     * @param subtitle what the region is and how it was costed, one line
     */
    public GanttChart(IssueSchedule schedule, long base, String title, String subtitle) {
        this(schedule, null, base, title, subtitle);
    }

    /**
     * @param schedule what to draw
     * @param core     how the schedule's costs were chosen: identified from the recording's
     *                 CPU, or assumed; null if they were chosen by name, in which case
     *                 {@linkplain Microarchitecture#DEFAULT_AARCH64 the defaults} count as
     *                 assumed
     * @param base     the address offsets are counted from: the method's first instruction
     * @param title    the method's name
     * @param subtitle what the region is, one line
     */
    public GanttChart(IssueSchedule schedule, Microarchitecture core, long base, String title, String subtitle) {
        this(schedule, core, null, base, title, subtitle);
    }

    /**
     * A chart of {@code schedule} whose SVE vectors are {@code sve} long (null if the code
     * has none), which the page states with where the length came from.
     */
    public GanttChart(IssueSchedule schedule, Microarchitecture core, Analysis.SveVectorLength sve, long base,
            String title, String subtitle) {
        this.schedule = schedule;
        this.sve = sve;
        this.core = core;
        this.base = base;
        this.title = title;
        this.subtitle = subtitle;
    }

    /**
     * Names the instructions of the stubs spliced into the schedule's code by their stub
     * and offset in it ({@code copy_byte_f+0x20}), tints their rows and says in their
     * tooltips which calls lead there. {@code spliced}'s control flow must be the schedule's.
     */
    public GanttChart withSplicedCode(SplicedCode spliced) {
        this.spliced = spliced;
        return this;
    }

    /**
     * Shows each instruction's JVM-level role, where it has one: a tag beside its bar and an
     * explanation in its tooltip.
     */
    public GanttChart withRoles(InstructionRoles roles) {
        this.roles = roles;
        return this;
    }

    /**
     * Shows the rules' findings: each finding with an instruction in the chart gets a colour
     * and a lane in the rules column, at the chart's far left: a key at its top and a strip
     * beside each row of an instruction it implicates, with a faint band behind the row's
     * text. Hovering a strip or key (whose tooltip names the rule) highlights all of the
     * finding's rows, across the cycles too, and clicking one keeps them highlighted until it
     * is clicked again. Below the chart each finding is listed with its rule, its summary and
     * what the rule looks for (hovering and clicking work there too); findings with no
     * instruction in the chart are listed as elsewhere in the method.
     *
     * @param findings      the findings to show, the ones covering most samples first
     * @param minorFindings how many more were left out for covering under
     *                      {@code minorPercent}% of the method's samples, which the page says
     */
    public GanttChart withFindings(List<Analysis.Finding> findings, int minorFindings, int minorPercent) {
        this.findings = List.copyOf(findings);
        this.minorFindings = minorFindings;
        this.minorPercent = minorPercent;
        return this;
    }

    // The findings with an instruction in the chart, in the order given: their indexes are
    // their colours.
    private List<Analysis.Finding> charted() {
        java.util.Set<Long> drawn = new java.util.HashSet<>();
        List<Instruction> code = schedule.controlFlow().instructions();
        for (IssueSchedule.Row row : schedule.rows()) {
            drawn.add(code.get(row.instruction()).address());
        }
        return findings.stream().filter(finding -> finding.addresses().stream().anyMatch(drawn::contains)).toList();
    }

    // For each address in the chart, the indexes into charted() of the findings implicating it.
    private Map<Long, List<Integer>> implicated(List<Analysis.Finding> charted) {
        Map<Long, List<Integer>> implicated = new HashMap<>();
        for (int k = 0; k < charted.size(); k++) {
            for (long address : charted.get(k).addresses()) {
                implicated.computeIfAbsent(address, a -> new ArrayList<>()).add(k);
            }
        }
        return implicated;
    }

    private static String findingColour(int k) {
        return FINDING[k % FINDING.length];
    }

    // The JVM-level role of a row's instruction; none for a stub's, whose code C2 didn't make.
    private Optional<InstructionRoles.Role> role(IssueSchedule.Row row) {
        return roles == null || splicedFrom(row.instruction()).isPresent() ? Optional.empty()
                : roles.of(row.instruction());
    }

    /** The chart as a complete HTML page. */
    public String html() {
        StringBuilder page = new StringBuilder();
        page.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n<title>")
                .append(escape(title)).append("</title>\n<style>\n")
                .append("body{margin:24px;background:#fff;color:").append(INK)
                .append(";font:13px/1.45 system-ui,-apple-system,Segoe UI,sans-serif}\n")
                .append("h1{font-size:16px;margin:0 0 4px;font-family:").append(FONT).append("}\n")
                .append("p{margin:2px 0;color:").append(MUTED).append("}\n")
                .append(".legend{display:flex;flex-wrap:wrap;gap:6px 20px;align-items:center;margin:12px 0 16px}\n")
                .append(".legend span{display:inline-flex;align-items:center;gap:6px}\n")
                .append(".model{font-size:11px}\n")
                .append(".warning{color:#8a4b00;background:#fff4e0;border:1px solid #f0c27a;border-radius:3px;")
                .append("padding:4px 8px;margin:6px 0;display:inline-block}\n")
                .append(".chart{overflow:auto}\nsvg text{font-family:").append(FONT).append("}\n")
                .append("svg .bar:hover rect{stroke:").append(INK).append(";stroke-width:1.5}\n")
                .append(findingStyles())
                .append("</style>\n</head>\n<body>\n<h1>").append(escape(title)).append("</h1>\n<p>")
                .append(escape(subtitle)).append("</p>\n");
        page.append("<p style=\"color:").append(INK).append("\">");
        ipc().ifPresent(ipc -> page.append("<b>").append(escape(ipc)).append("</b>, "));
        page.append(escape(costsUsed())).append("</p>\n");
        if (sve != null) {
            page.append(sve.reason().startsWith("assumed") ? "<p class=\"warning\">&#9888; SVE vectors of "
                    : "<p class=\"model\">SVE vectors of ").append(sve.bits()).append(" bits (")
                    .append(sve.bytes() / 8).append(" 64-bit elements high): ").append(escape(sve.reason()))
                    .append(".</p>\n");
        }
        if (ipcWithheld != null) {
            page.append("<p class=\"warning\">&#9888; ").append(escape(capitalise(ipcWithheld)))
                    .append(". The chart still shows how the instructions issue, the call included.</p>\n");
        }
        if (assumed()) {
            page.append("<p class=\"warning\">&#9888; ").append(escape(assumedWarning())).append("</p>\n");
        }
        legend(page);
        if (spliced != null && !collapsible(schedule.rows(), spliceBoxes(schedule.rows())).isEmpty()) {
            page.append("<p class=\"model\">StubRoutines intrinsics aren't your code, so they're collapsed to their "
                    + "box at the call, with a bar over the cycles they take: click a stub's label to expand it, or "
                    + "<a href=\"#\" data-intrinsics=\"expand\">expand all</a> / "
                    + "<a href=\"#\" data-intrinsics=\"collapse\">collapse all</a>.</p>\n");
        }
        page.append("<div class=\"chart\">\n");
        svg(page, false);
        page.append("</div>\n");
        findings(page);
        if (!charted().isEmpty()) {
            page.append(FOCUS_SCRIPT);
        }
        page.append("</body>\n</html>\n");
        return page.toString();
    }

    /**
     * The chart alone, as a standalone SVG document (for a README): the page's legend and
     * notes aren't included, and hovering shows each bar's costs only where the viewer
     * shows titles.
     */
    public String svg() {
        StringBuilder svg = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        svg(svg, true);
        return svg.toString();
    }

    // The LLVM scheduling model the costs come from, and the CPU and architecture they are for.
    private String costsUsed() {
        InstructionCosts costs = schedule.costs();
        String model = costs.model().equals(costs.cpu()) ? "LLVM's " + costs.cpu() + " scheduling model"
                : "LLVM's " + costs.model() + " scheduling model, which it uses for " + costs.cpu();
        return "on " + model + " (" + costs.architecture() + ", dispatching " + costs.dispatchWidth()
                + " micro-ops a cycle)" + (core == null || core.assumed() ? "" : ": " + core.reason());
    }

    // Whether the costs are a default core's rather than the recording's.
    private boolean assumed() {
        if (core != null) {
            return core.assumed();
        }
        String cpu = schedule.costs().cpu();
        return cpu.equals(Microarchitecture.DEFAULT_AARCH64) || cpu.equals(Microarchitecture.DEFAULT_X86);
    }

    private String assumedWarning() {
        String cpu = schedule.costs().cpu();
        return "These are the costs of " + cpu + ", the default for " + schedule.costs().architecture()
                + (core != null ? " (" + core.reason() + ")" : "")
                + ", not of the core the code ran on: latencies, throughputs and the dispatch width may differ, "
                + "and with them the chart and the inferred IPC.";
    }

    // The schedule's inferred IPC in a line, with offsets from the method's start.
    private Optional<String> ipc() {
        if (ipcWithheld != null) {
            return Optional.empty();
        }
        return schedule.inferredIpc().map(ipc -> Analysis.describe(ipc, this::where));
    }

    /**
     * Marks the call at {@code address} as one into the interpreter: a warning icon after its
     * bar, explaining that its cost isn't modelled ({@link Analysis#INTERPRETER_CALL_COST}),
     * or -1 for none.
     */
    public GanttChart withInterpreterCall(long address) {
        this.interpreterCall = address;
        return this;
    }

    /**
     * Says why no IPC is inferred for the region instead of inferring one: {@code reason}
     * ({@link Analysis#ipcWithheld}), or null to infer it as usual.
     */
    public GanttChart withIpcWithheld(String reason) {
        this.ipcWithheld = reason;
        return this;
    }

    private static String capitalise(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    // Hovering a finding's colour (a strip beside its rows, its key above them, or its entry
    // in the list below the chart) highlights its rows; clicking keeps them highlighted until
    // clicked again.
    // Collapses and expands spliced stubs in the SVG it is in: SPANS is, per collapsible
    // stub, the vertical span its hidden rows take and the stubs it is inside. Every
    // vertical coordinate is moved up by the collapsed spans above it (one inside a span goes
    // to its top); an element is hidden if a stub hiding it (data-in) is collapsed, or by
    // data-collapsed/data-expanded. All stubs start collapsed.
    private static final String COLLAPSE_SCRIPT = """
            (function () {
              var svg = document.currentScript.parentNode, spans = SPANS;
              var collapsed = spans.map(function () { return true; });
              var elements = [].slice.call(svg.querySelectorAll('rect,text,line,path,g')).filter(function (e) {
                return !e.closest('defs');
              });
              elements.forEach(function (e) {
                e._o = {};
                ['y', 'y1', 'y2', 'height', 'd'].forEach(function (a) {
                  if (e.hasAttribute(a)) { e._o[a] = e.getAttribute(a); }
                });
              });
              var height = +svg.getAttribute('height');
              function path(d, f) {
                return d.replace(/([MLHVC])([^MLHVC]*)/g, function (m, c, args) {
                  var n = args.trim().split(/[\\s,]+/).filter(String).map(Number);
                  if (c === 'H') { return m; }
                  if (c === 'V') { return 'V' + f(n[0]).toFixed(1) + ' '; }
                  var out = c;
                  for (var i = 0; i + 1 < n.length; i += 2) { out += n[i] + ',' + f(n[i + 1]).toFixed(1) + ' '; }
                  return out;
                });
              }
              function layout() {
                var active = spans.filter(function (s, i) {
                  return collapsed[i] && !s[2].some(function (a) { return collapsed[a]; });
                }).sort(function (a, b) { return a[0] - b[0]; });
                function f(y) {
                  var shift = 0;
                  for (var i = 0; i < active.length; i++) {
                    if (y >= active[i][1]) { shift += active[i][1] - active[i][0]; }
                    else if (y > active[i][0]) { return active[i][0] - shift; }
                    else { break; }
                  }
                  return y - shift;
                }
                elements.forEach(function (e) {
                  var hide = false, tagged = false, v;
                  if ((v = e.getAttribute('data-in')) !== null) {
                    tagged = true;
                    hide = v.split(' ').some(function (i) { return collapsed[+i]; });
                  }
                  if ((v = e.getAttribute('data-collapsed')) !== null) { tagged = true; hide = hide || !collapsed[+v]; }
                  if ((v = e.getAttribute('data-expanded')) !== null) { tagged = true; hide = hide || collapsed[+v]; }
                  if (tagged) { e.style.display = hide ? 'none' : ''; }
                  var o = e._o;
                  if (o.y !== undefined || (e.localName === 'rect' && o.height !== undefined)) {
                    var y = o.y !== undefined ? +o.y : 0, top = f(y);
                    if (o.y !== undefined) { e.setAttribute('y', top.toFixed(1)); }
                    if (o.height !== undefined) {
                      e.setAttribute('height', Math.max(0, f(y + +o.height) - top).toFixed(1));
                    }
                  }
                  if (o.y1 !== undefined) {
                    e.setAttribute('y1', f(+o.y1).toFixed(1));
                    e.setAttribute('y2', f(+o.y2).toFixed(1));
                  }
                  if (o.d !== undefined) { e.setAttribute('d', path(o.d, f)); }
                });
                var h = f(height), box = svg.getAttribute('viewBox').split(' ');
                box[3] = h.toFixed(0);
                svg.setAttribute('height', h.toFixed(0));
                svg.setAttribute('viewBox', box.join(' '));
                svg.querySelectorAll('[data-box]').forEach(function (g) {
                  g.querySelector('.toggle').textContent = collapsed[+g.getAttribute('data-box')] ? '\u25b8 ' : '\u25be ';
                });
              }
              svg.querySelectorAll('[data-box]').forEach(function (g) {
                g.addEventListener('click', function () {
                  var i = +g.getAttribute('data-box');
                  collapsed[i] = !collapsed[i];
                  layout();
                });
              });
              document.querySelectorAll('[data-intrinsics]').forEach(function (a) {
                a.addEventListener('click', function (event) {
                  event.preventDefault();
                  var collapse = a.getAttribute('data-intrinsics') === 'collapse';
                  collapsed = collapsed.map(function () { return collapse; });
                  layout();
                });
              });
              layout();
            })();
            """;

    private static final String FOCUS_SCRIPT = """
            <script>
            (function () {
              var pinned = null;
              var items = document.querySelectorAll('[data-k]');
              function focus(k) {
                if (k === null) { delete document.body.dataset.focus; } else { document.body.dataset.focus = k; }
              }
              items.forEach(function (item) {
                var k = item.getAttribute('data-k');
                item.addEventListener('mouseenter', function () { focus(k); });
                item.addEventListener('mouseleave', function () { focus(pinned); });
                item.addEventListener('click', function () {
                  pinned = pinned === k ? null : k;
                  items.forEach(function (other) {
                    other.classList.toggle('pinned', other.getAttribute('data-k') === pinned);
                  });
                  focus(pinned);
                });
              });
            })();
            </script>
            """;

    private String findingStyles() {
        StringBuilder css = new StringBuilder();
        css.append(".findings{margin:12px 0;max-width:1100px}\n")
                .append(".findings h2{font-size:13px;margin:0 0 6px}\n")
                .append(".finding{display:flex;gap:8px;align-items:flex-start;padding:4px 6px;border-radius:4px;")
                .append("border:1px solid transparent}\n")
                .append(".finding[data-k]{cursor:pointer}\n.finding[data-k]:hover,.finding.pinned{background:#f6f6f6;")
                .append("border-color:#d0d0d0}\n")
                .append(".finding .swatch{flex:none;width:12px;height:12px;border-radius:2px;margin-top:3px}\n")
                .append(".finding .rule{font-weight:600;font-family:").append(FONT).append("}\n")
                .append(".finding .about{color:").append(MUTED).append(";font-size:12px}\n")
                .append(".findings details{margin-top:4px;color:").append(MUTED).append("}\n")
                .append("svg .band{fill-opacity:0.12}\nsvg .band.plot{fill-opacity:0}\n")
                .append("body[data-focus] svg .band{fill-opacity:0.03}\nbody[data-focus] svg .band.plot{fill-opacity:0}\n")
                .append("body[data-focus] svg .mark{opacity:0.25}\n")
                .append("svg .mark,svg .key{cursor:pointer}\nsvg .key.pinned{stroke:").append(INK)
                .append(";stroke-width:1.5}\n");
        for (int k = 0; k < findings.size(); k++) {
            css.append(String.format(Locale.ROOT, "body[data-focus=\"%d\"] svg .band.f%d{fill-opacity:0.35}%n", k, k))
                    .append(String.format(Locale.ROOT, "body[data-focus=\"%d\"] svg .band.plot.f%d{fill-opacity:0.16}%n",
                            k, k))
                    .append(String.format(Locale.ROOT, "body[data-focus=\"%d\"] svg .mark.f%d{opacity:1}%n", k, k));
        }
        return css.toString();
    }

    // The findings below the chart: those drawn in it with their colours, then the rest.
    private void findings(StringBuilder page) {
        if (findings.isEmpty() && minorFindings == 0) {
            return;
        }
        List<Analysis.Finding> charted = charted();
        List<Analysis.Finding> elsewhere = findings.stream().filter(finding -> !charted.contains(finding)).toList();
        Map<Long, List<Integer>> implicated = implicated(charted);
        page.append("<div class=\"findings\">\n<h2>Findings</h2>\n");
        if (charted.isEmpty()) {
            page.append("<p>No finding implicates an instruction in this chart.</p>\n");
        }
        for (int k = 0; k < charted.size(); k++) {
            Analysis.Finding finding = charted.get(k);
            int k0 = k;
            long rows = schedule.rows().stream().filter(row -> implicated.getOrDefault(
                    schedule.controlFlow().instructions().get(row.instruction()).address(), List.of()).contains(k0))
                    .count();
            page.append("<div class=\"finding\" data-k=\"").append(k).append("\"><span class=\"swatch\" style=\"background:")
                    .append(findingColour(k)).append("\"></span><div>");
            finding(page, finding, String.format(Locale.ROOT, " (%d row%s shaded)", rows, rows == 1 ? "" : "s"));
            page.append("</div></div>\n");
        }
        if (!elsewhere.isEmpty()) {
            page.append("<details><summary>").append(elsewhere.size()).append(elsewhere.size() == 1 ? " finding" : " findings")
                    .append(" elsewhere in the method, not in this chart</summary>\n");
            for (Analysis.Finding finding : elsewhere) {
                page.append("<div class=\"finding\"><span class=\"swatch\"></span><div>");
                finding(page, finding, "");
                page.append("</div></div>\n");
            }
            page.append("</details>\n");
        }
        if (minorFindings > 0) {
            page.append("<p class=\"model\">").append(minorFindings).append(minorFindings == 1 ? " finding" : " findings")
                    .append(" covering under ").append(minorPercent)
                    .append("% of the method's samples not shown (--all-findings shows them).</p>\n");
        }
        page.append("</div>\n");
    }

    // A strip's or key's tooltip: the rule's name first, then the finding.
    private static String findingTitle(Analysis.Finding finding) {
        return finding.rule() + "\n" + finding.summary() + "\n(click to keep its instructions highlighted)";
    }

    private static void finding(StringBuilder page, Analysis.Finding finding, String shaded) {
        page.append("<span class=\"rule\">").append(escape(finding.rule())).append("</span> ")
                .append(escape(finding.summary())).append(escape(shaded));
        String about = Analysis.RULES.get(finding.rule());
        if (about != null) {
            page.append("<div class=\"about\">").append(escape(about)).append("</div>");
        }
    }

    private void legend(StringBuilder page) {
        long max = maxSamples();
        page.append("<div class=\"legend\">\n<span>samples 0 ");
        page.append("<svg width=\"140\" height=\"12\"><defs><linearGradient id=\"heat\">");
        for (int i = 0; i < HEAT.length; i++) {
            page.append(String.format(Locale.ROOT, "<stop offset=\"%.3f\" stop-color=\"%s\"/>",
                    (double) i / (HEAT.length - 1), HEAT[i]));
        }
        page.append("</linearGradient></defs><rect width=\"140\" height=\"12\" rx=\"2\" fill=\"url(#heat)\"/></svg> ")
                .append(max).append("</span>\n");
        page.append("<span><svg width=\"22\" height=\"12\"><rect x=\"0.5\" y=\"0.5\" width=\"21\" height=\"11\" rx=\"2\" fill=\"")
                .append(UNSAMPLED).append("\" stroke=\"#999\"/></svg>no samples</span>\n");
        page.append("<span><svg width=\"22\" height=\"12\"><rect x=\"0.5\" y=\"0.5\" width=\"21\" height=\"11\" rx=\"2\" fill=\"")
                .append(GREYED).append("\"/></svg>arm not taken (no samples, its sibling has some)</span>\n");
        page.append("<span><svg width=\"22\" height=\"14\"><rect x=\"1.5\" y=\"1.5\" width=\"19\" height=\"11\" fill=\"none\" ")
                .append("stroke=\"").append(INK).append("\" stroke-width=\"2.5\"/></svg>basic block</span>\n");
        page.append("<span><svg width=\"22\" height=\"14\"><rect x=\"1\" y=\"1\" width=\"20\" height=\"12\" fill=\"none\" ")
                .append("stroke=\"").append(INK).append("\" stroke-dasharray=\"2 2\"/></svg>branch arm</span>\n");
        page.append("<span><svg width=\"22\" height=\"12\"><rect x=\"0.5\" y=\"0.5\" width=\"21\" height=\"11\" rx=\"2\" ")
                .append("fill=\"#f4f4f4\" stroke=\"#9e9e9e\" stroke-dasharray=\"3 2\"/></svg>load folded into the next bar's ")
                .append("instruction: waits only for its address</span>\n");
        page.append("<span><svg width=\"26\" height=\"10\"><path d=\"M25,5 H1\" stroke=\"").append(DEPENDENCY)
                .append("\" stroke-width=\"0.8\" stroke-dasharray=\"3 2\" stroke-opacity=\"0.6\"/></svg>data: waits for a register ")
                .append("it reads (or a branch for its flags)</span>\n");
        page.append("<span><svg width=\"26\" height=\"10\"><path d=\"M25,5 H1\" stroke=\"").append(INK)
                .append("\" stroke-dasharray=\"2 2\" stroke-opacity=\"0.35\"/></svg>a loop's back-edge to its first ")
                .append("instruction</span>\n");
        page.append("<span><svg width=\"26\" height=\"10\"><path d=\"M1,5 H19\" stroke=\"").append(INK)
                .append("\" stroke-width=\"2\" stroke-opacity=\"0.8\"/><path d=\"M18,1 L25,5 L18,9 z\" fill=\"").append(INK)
                .append("\"/></svg>control flow from a basic block to the next</span>\n");
        if (interpreterCall >= 0 && schedule.rows().stream()
                .anyMatch(row -> schedule.controlFlow().instructions().get(row.instruction()).address() == interpreterCall)) {
            page.append("<span><span style=\"color:").append(WARNING).append("\">&#9888;</span> ")
                    .append(escape(Analysis.INTERPRETER_CALL_COST)).append("</span>\n");
        }
        if (spliced != null && schedule.rows().stream().anyMatch(row -> splicedFrom(row.instruction()).isPresent())) {
            page.append("<span><svg width=\"22\" height=\"14\"><rect x=\"1\" y=\"1\" width=\"20\" height=\"12\" rx=\"3\" ")
                    .append("fill=\"").append(SPLICED).append("\" stroke=\"").append(SPLICE_BOX).append("\" stroke-width=\"1.5\"/>")
                    .append("</svg>a StubRoutines stub (intrinsic) spliced in at its call, as if inlined, with the samples ")
                    .append("taken in it for that call; its box starts at the call and is labelled with its name</span>\n");
        }
        if (roles != null && !roles.all().isEmpty()) {
            page.append("<span><i style=\"color:").append(ROLE).append("\">role</i> what the JVM added the ")
                    .append("instruction for: hover it for an explanation</span>\n");
        }
        if (!charted().isEmpty()) {
            page.append("<span><svg width=\"22\" height=\"12\"><rect x=\"0\" y=\"0\" width=\"").append(MARK_WIDTH)
                    .append("\" height=\"12\" fill=\"").append(findingColour(0)).append("\"/><rect x=\"6\" y=\"1\" ")
                    .append("width=\"16\" height=\"10\" fill=\"").append(findingColour(0)).append("\" fill-opacity=\"0.13\"/>")
                    .append("</svg>an instruction a rule's finding implicates, in the finding's colour: hover a strip in the ")
                    .append("rules column to highlight all of its instructions, click it to keep them highlighted; the ")
                    .append("findings are explained below the chart</span>\n");
        }
        page.append("<span>bar width: latency (cycles); height: 64-bit elements held (scalar 1, xmm/NEON 2, ymm 4, zmm 8, SVE its vector length)</span>\n");
        page.append("</div>\n");
        page.append("<p class=\"model\">Model: instructions dispatch in order, ")
                .append(schedule.costs().dispatchWidth())
                .append(" micro-ops a cycle, and each starts once the registers it reads are ready and its kind's ")
                .append("reciprocal throughput allows (registers renamed, unbounded window); a conditional branch waits for ")
                .append("the instruction that set its flags, and the loop control closing an iteration (back-edge branch, ")
                .append("compare, induction update) starts after the rest of it. A load waits for the last store on its ")
                .append("way in to the same address, when the address's base and displacement don't change within the ")
                .append("loop (a field, a stack slot); other memory dependencies aren't modelled. ")
                .append("Each basic block is drawn once: code after a branch's arms join starts as if the hottest arm ")
                .append("(the way in with most samples) had been taken, and waits only for its producers.")
                .append(schedule.truncated() ? " The chart stops at " + IssueSchedule.MAXIMUM_ROWS + " rows." : "")
                .append("</p>\n");
    }

    private void svg(StringBuilder out, boolean standalone) {
        List<IssueSchedule.Row> rows = schedule.rows();
        List<Instruction> code = schedule.controlFlow().instructions();
        int count = rows.size();
        // Vertical layout: gaps between block spans, room above each arm for its label.
        Map<Integer, Integer> armHeaders = new HashMap<>();
        for (IssueSchedule.Arm arm : schedule.arms()) {
            armHeaders.merge(arm.firstRow(), 1, Integer::sum);
        }
        // Spliced stubs' boxes have a label above them too.
        List<SpliceBox> spliceBoxes = spliceBoxes(rows);
        for (SpliceBox box : spliceBoxes) {
            armHeaders.merge(box.firstRow(), 1, Integer::sum);
        }
        // Each label's line among those above its first row: the boxes ending lowest
        // (outermost) first, arms before stubs ending on the same row.
        Map<Object, Integer> stacking = new HashMap<>();
        Map<Integer, List<Object>> startingAt = new HashMap<>();
        for (IssueSchedule.Arm arm : schedule.arms()) {
            startingAt.computeIfAbsent(arm.firstRow(), r -> new ArrayList<>()).add(arm);
        }
        for (SpliceBox box : spliceBoxes) {
            startingAt.computeIfAbsent(box.firstRow(), r -> new ArrayList<>()).add(box);
        }
        for (List<Object> boxes : startingAt.values()) {
            boxes.sort(Comparator.comparingInt((Object box) -> -(box instanceof IssueSchedule.Arm arm ? arm.lastRow()
                    : ((SpliceBox) box).lastRow())).thenComparingInt(box -> box instanceof IssueSchedule.Arm arm
                            ? arm.depth() : 1000 + ((SpliceBox) box).depth()));
            for (int i = 0; i < boxes.size(); i++) {
                stacking.put(boxes.get(i), i);
            }
        }
        Map<Integer, Boolean> spanStarts = new HashMap<>();
        for (IssueSchedule.BlockSpan span : schedule.blockSpans()) {
            spanStarts.put(span.firstRow(), true);
        }
        double[] top = new double[count];
        double[] height = new double[count];
        double y = AXIS_HEIGHT + 6;
        for (int r = 0; r < count; r++) {
            if (r > 0 && spanStarts.containsKey(r)) {
                y += BLOCK_GAP;
            }
            y += armHeaders.getOrDefault(r, 0) * ARM_HEADER;
            top[r] = y;
            height[r] = rows.get(r).lanes() * LANE_HEIGHT;
            y += height[r] + ROW_GAP;
        }
        double chartBottom = y + 8;
        // Intrinsics aren't the user's code: each stub whose call is charted can be collapsed
        // to its box around the call, and is until expanded. Its rows after the call are
        // hidden, with everything they own (data-in), and the chart closes up over them.
        List<SpliceBox> collapsible = collapsible(rows, spliceBoxes);
        Map<Integer, List<Integer>> owners = new HashMap<>();
        Map<Integer, Integer> callBox = new HashMap<>();
        for (int c = 0; c < collapsible.size(); c++) {
            SpliceBox box = collapsible.get(c);
            callBox.put(box.firstRow(), c);
            for (int r = box.firstRow() + 1; r <= box.lastRow(); r++) {
                owners.computeIfAbsent(r, unused -> new ArrayList<>()).add(c);
            }
        }
        // Horizontal layout: the instruction column, then the cycles.
        int textLength = 0;
        for (IssueSchedule.Row row : rows) {
            textLength = Math.max(textLength, label(code.get(row.instruction())).length());
        }
        List<Analysis.Finding> charted = charted();
        Map<Long, List<Integer>> implicated = implicated(charted);
        double markX = 8;
        double offsetX = markX + (charted.isEmpty() ? 0 : Math.max(charted.size() * MARK_STEP, 5 * CHAR_WIDTH) + 8);
        int whereLength = 6;
        for (IssueSchedule.Row row : rows) {
            whereLength = Math.max(whereLength, where(code.get(row.instruction())).length());
        }
        double textX = offsetX + (Math.min(whereLength, 40) + 2) * CHAR_WIDTH;
        double roleX = textX + Math.min(textLength, 56) * CHAR_WIDTH + 12;
        int roleLength = 0;
        for (IssueSchedule.Row row : rows) {
            roleLength = Math.max(roleLength, role(row).map(role -> role.tag().length()).orElse(0));
        }
        double samplesX = roleX + (roleLength == 0 ? 0 : roleLength * CHAR_WIDTH + 14) + 7 * CHAR_WIDTH;
        int maxDepth = 0;
        for (IssueSchedule.Arm arm : schedule.arms()) {
            maxDepth = Math.max(maxDepth, arm.depth() + 1);
        }
        // Links between blocks that aren't next to each other, or into an arm (whose label is
        // above it), run down lanes left of the chart: one per link overlapping another.
        List<IssueSchedule.Link> links = schedule.links();
        int[] linkLane = new int[links.size()];
        List<Integer> laneEnds = new ArrayList<>();
        for (int l = 0; l < links.size(); l++) {
            IssueSchedule.Link link = links.get(l);
            linkLane[l] = -1;
            if (link.toRow() == link.fromRow() + 1 && !armHeaders.containsKey(link.toRow())) {
                continue;
            }
            int low = Math.min(link.fromRow(), link.toRow());
            int high = Math.max(link.fromRow(), link.toRow());
            int chosen = -1;
            for (int lane = 0; lane < laneEnds.size() && chosen < 0; lane++) {
                if (laneEnds.get(lane) < low) {
                    chosen = lane;
                }
            }
            if (chosen < 0) {
                chosen = laneEnds.size();
                laneEnds.add(high);
            } else {
                laneEnds.set(chosen, high);
            }
            linkLane[l] = chosen;
        }
        int maxSpliceDepth = spliceBoxes.stream().mapToInt(SpliceBox::depth).max().orElse(0);
        // How far left of the plot the boxes reach: arms, then spliced stubs around them.
        double boxReach = ARM_PADDING + 4 * maxDepth + (maxSpliceDepth == 0 ? 0 : SPLICE_PADDING * maxSpliceDepth + 2);
        double plotX = samplesX + 14 + boxReach - ARM_PADDING
                + (laneEnds.isEmpty() ? 0 : 6 + LINK_LANE * laneEnds.size());
        int cycles = IssueSchedule.width(rows);
        // Room after the last cycle for bar labels that don't fit their bar, and exits.
        double overflow = 0;
        for (IssueSchedule.Row row : rows) {
            Instruction instruction = code.get(row.instruction());
            double barWidth = row.cycles() * CYCLE_WIDTH;
            double labelWidth = barLabel(instruction, barWidth).length() * BAR_CHAR_WIDTH + 8;
            double extra = (labelWidth > barWidth - 4 ? labelWidth : 0)
                    + (row.exits().isEmpty() ? 0 : 12 + (7 + 8 * row.exits().size()) * 6.2);
            overflow = Math.max(overflow, (row.end() - cycles) * CYCLE_WIDTH + extra);
        }
        double plotRight = plotX + cycles * CYCLE_WIDTH;
        double gutter = plotRight + Math.max(overflow, 0) + 16;
        // Each spliced stub's box, wide enough for its label; the back-edges run outside them.
        Map<SpliceBox, double[]> spliceX = new HashMap<>();
        for (SpliceBox box : spliceBoxes) {
            int maxEnd = 0;
            for (int r = box.firstRow(); r <= box.lastRow(); r++) {
                maxEnd = Math.max(maxEnd, rows.get(r).end());
            }
            double pad = ARM_PADDING + 4.0 * maxDepth + SPLICE_PADDING * (maxSpliceDepth - box.depth() + 1);
            double x0 = plotX - pad;
            double x1 = Math.max(plotX + maxEnd * CYCLE_WIDTH + pad, x0 + (spliceLabel(box).length() + 2) * SPLICE_CHAR_WIDTH + 10);
            spliceX.put(box, new double[] {x0, x1});
        }
        // An outer stub's box encloses the boxes of the stubs it calls.
        List<SpliceBox> deepestFirst = new ArrayList<>(spliceBoxes);
        deepestFirst.sort(Comparator.comparingInt(SpliceBox::depth).reversed());
        for (SpliceBox inner : deepestFirst) {
            for (SpliceBox outer : spliceBoxes) {
                if (outer.depth() < inner.depth() && outer.firstRow() <= inner.firstRow()
                        && outer.lastRow() >= inner.lastRow()) {
                    double[] x = spliceX.get(outer);
                    x[1] = Math.max(x[1], spliceX.get(inner)[1] + SPLICE_PADDING * (inner.depth() - outer.depth()));
                }
            }
        }
        for (double[] x : spliceX.values()) {
            gutter = Math.max(gutter, x[1] + 10);
        }
        // Room for the back-edges' lanes and their "loop <where>" labels.
        int loopLabel = 0;
        for (IssueSchedule.BackEdge edge : schedule.backEdges()) {
            loopLabel = Math.max(loopLabel, ("loop " + where(code.get(rows.get(edge.toRow()).instruction()))).length());
        }
        double width = gutter + 14 * schedule.backEdges().size() + Math.max(80, loopLabel * 6.2 + 12);
        out.append(String.format(Locale.ROOT, "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"%.0f\" height=\"%.0f\" "
                + "viewBox=\"0 0 %.0f %.0f\" role=\"img\" font-family=\"%s\">%n", width, chartBottom, width, chartBottom,
                FONT));
        out.append("<defs><marker id=\"dependency\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" markerWidth=\"5\" "
                + "markerHeight=\"5\" orient=\"auto-start-reverse\"><path d=\"M0,1 L10,5 L0,9 z\" fill=\"" + DEPENDENCY
                + "\"/></marker><marker id=\"link\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" markerWidth=\"4\" "
                + "markerHeight=\"4\" orient=\"auto\"><path d=\"M0,0 L10,5 L0,10 z\" fill=\"" + INK + "\"/></marker>"
                + "<marker id=\"link-greyed\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" markerWidth=\"4\" "
                + "markerHeight=\"4\" orient=\"auto\"><path d=\"M0,0 L10,5 L0,10 z\" fill=\"#a8a8a8\"/></marker></defs>\n");
        out.append(String.format(Locale.ROOT, "<rect width=\"%.0f\" height=\"%.0f\" fill=\"#fff\"/>%n", width,
                chartBottom));
        // Cycle grid and axis.
        int step = cycles > 60 ? 5 : cycles > 30 ? 2 : 1;
        for (int c = 0; c <= cycles; c++) {
            double x = plotX + c * CYCLE_WIDTH;
            out.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\"/>%n",
                    x, AXIS_HEIGHT, x, chartBottom - 4, c % 5 == 0 ? "#e2e2e2" : "#f2f2f2"));
            if (c < cycles && c % step == 0) {
                out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"%s\" "
                        + "text-anchor=\"middle\">%d</text>%n", x + CYCLE_WIDTH / 2.0, AXIS_HEIGHT - 8, MUTED, c));
            }
        }
        out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"12\" font-size=\"10\" fill=\"%s\">cycle</text>%n",
                plotX, MUTED));
        if (standalone) {
            // The page says it above the chart.
            ipc().or(() -> Optional.ofNullable(ipcWithheld).map(reason -> reason.substring(0, reason.indexOf(" ("))))
                    .ifPresent(ipc -> out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"12\" "
                            + "font-size=\"10\" font-weight=\"600\" fill=\"%s\">%s</text>%n", plotX + 8 * CHAR_WIDTH,
                            INK, escape(ipc))));
        }
        out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"%s\">offset</text>%n",
                offsetX, AXIS_HEIGHT - 8, MUTED));
        if (!charted.isEmpty()) {
            // The rules column: its title, then a key per finding over its lane of strips.
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"12\" font-size=\"10\" fill=\"%s\">rules</text>%n",
                    markX, MUTED));
            for (int k = 0; k < charted.size(); k++) {
                out.append(String.format(Locale.ROOT, "<rect class=\"key f%d\" data-k=\"%d\" x=\"%.1f\" y=\"%d\" "
                        + "width=\"%d\" height=\"12\" rx=\"1.5\" fill=\"%s\"><title>%s</title></rect>%n", k, k,
                        markX + k * MARK_STEP, AXIS_HEIGHT - 19, MARK_WIDTH, findingColour(k),
                        escape(findingTitle(charted.get(k)))));
            }
        }
        out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"%s\">instruction</text>%n",
                textX, AXIS_HEIGHT - 8, MUTED));
        if (samplesX > roleX + 7 * CHAR_WIDTH) {
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"%s\">role "
                    + "(hover)</text>%n", roleX, AXIS_HEIGHT - 8, MUTED));
        }
        out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"%s\" "
                + "text-anchor=\"end\">samples</text>%n", samplesX, AXIS_HEIGHT - 8, MUTED));
        // Findings: a faint band behind each implicated row's instruction columns, under
        // everything else, and one across the cycles shown only for the highlighted finding.
        double columnsEnd = samplesX + 6;
        for (int r = 0; r < count; r++) {
            String in = inside(owners, r);
            open(out, in);
            for (int k : implicated.getOrDefault(code.get(rows.get(r).instruction()).address(), List.of())) {
                out.append(String.format(Locale.ROOT, "<rect class=\"band f%d\" x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" "
                        + "height=\"%.1f\" fill=\"%s\" fill-opacity=\"0.12\"/>", k, markX, top[r] - ROW_GAP / 2.0,
                        columnsEnd - markX, height[r] + ROW_GAP, findingColour(k)));
                out.append(String.format(Locale.ROOT, "<rect class=\"band plot f%d\" x=\"%.1f\" y=\"%.1f\" "
                        + "width=\"%.1f\" height=\"%.1f\" fill=\"%s\" fill-opacity=\"0\"/>%n", k, columnsEnd, top[r] - ROW_GAP / 2.0,
                        width - columnsEnd, height[r] + ROW_GAP, findingColour(k)));
            }
            close(out, in);
        }
        // Arms, outermost first, so the inner boxes are drawn over them.
        List<IssueSchedule.Arm> arms = new ArrayList<>(schedule.arms());
        arms.sort(Comparator.comparingInt(IssueSchedule.Arm::depth));
        for (IssueSchedule.Arm arm : arms) {
            int stacked = stacking.get(arm);
            int minStart = Integer.MAX_VALUE;
            int maxEnd = 0;
            for (int r = arm.firstRow(); r <= arm.lastRow(); r++) {
                minStart = Math.min(minStart, first(rows.get(r)));
                maxEnd = Math.max(maxEnd, rows.get(r).end());
            }
            double pad = ARM_PADDING + 4.0 * (maxDepth - 1 - arm.depth());
            int headers = armHeaders.getOrDefault(arm.firstRow(), 1);
            double boxTop = top[arm.firstRow()] - (headers - stacked) * ARM_HEADER + 2;
            double boxBottom = top[arm.lastRow()] + height[arm.lastRow()] + 3;
            double x0 = plotX - pad;
            double x1 = plotX + maxEnd * CYCLE_WIDTH + pad;
            String armIn = inside(owners, arm.firstRow());
            open(out, armIn);
            out.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" "
                    + "fill=\"%s\" stroke=\"%s\" stroke-width=\"1\" stroke-dasharray=\"2 2\"/>%n", x0, boxTop, x1 - x0,
                    boxBottom - boxTop, arm.greyed() ? "#f4f4f4" : "none", INK));
            Instruction branch = code.get(arm.branch());
            int target = schedule.controlFlow().blocks().get(arm.target()).start();
            boolean fallThrough = target == arm.branch() + 1;
            String armLabel = String.format(Locale.ROOT, "%s %s (%s) to %s: %d samples on its own code%s",
                    fallThrough ? "falls through" : "taken", where(branch), branch.mnemonic(),
                    where(code.get(target)), arm.samples(), arm.greyed() ? ", not taken" : "");
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10.5\" fill=\"%s\">%s</text>%n",
                    x0 + 4, boxTop + 11, arm.greyed() ? MUTED : INK, escape(armLabel)));
            close(out, armIn);
        }
        // Spliced stubs, outermost first: a solid box from the call through the stub's code,
        // outside the arms' boxes, labelled with the stub's name.
        List<SpliceBox> byDepth = new ArrayList<>(spliceBoxes);
        byDepth.sort(Comparator.comparingInt(SpliceBox::depth));
        for (SpliceBox box : byDepth) {
            int headers = armHeaders.getOrDefault(box.firstRow(), 1);
            double boxTop = top[box.firstRow()] - (headers - stacking.get(box)) * ARM_HEADER + 2;
            double boxBottom = top[box.lastRow()] + height[box.lastRow()] + 3 + SPLICE_PADDING * (maxSpliceDepth - box.depth());
            double x0 = spliceX.get(box)[0];
            double x1 = spliceX.get(box)[1];
            SplicedCode.Splice splice = spliced.splices().get(box.splice());
            String label = spliceLabel(box);
            int c = collapsible.indexOf(box);
            String tooltip = capitalise(splicedFrom(splice.first()).orElse(label))
                    + (c >= 0 ? "\n(click to expand or collapse: it isn't your code)" : "");
            out.append(String.format(Locale.ROOT, "<g class=\"splice\"%s%s><title>%s</title><rect x=\"%.1f\" y=\"%.1f\" "
                    + "width=\"%.1f\" height=\"%.1f\" rx=\"4\" fill=\"%s\" stroke=\"%s\" stroke-width=\"1.5\"/>"
                    + "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10.5\" fill=\"%s\">%s<tspan font-weight=\"700\">%s</tspan>%s"
                    + "</text></g>%n", inside(owners, box.firstRow()),
                    c >= 0 ? " data-box=\"" + c + "\" style=\"cursor:pointer\"" : "", escape(tooltip), x0, boxTop,
                    x1 - x0, boxBottom - boxTop, c >= 0 ? "#ffffff00" : "none",
                    box.samples() == 0 ? UNSAMPLED_SPLICE : SPLICE_BOX, x0 + 4, boxTop + 11,
                    box.samples() == 0 ? MUTED : SPLICE_BOX, c >= 0 ? "<tspan class=\"toggle\">\u25be </tspan>" : "", escape(splice.stub().name()),
                    escape(label.substring(splice.stub().name().length()))));
        }
        // Rows: the instruction column and the bars.
        long max = maxSamples();
        double[] textEnd = new double[count];
        for (int r = 0; r < count; r++) {
            IssueSchedule.Row row = rows.get(r);
            Instruction instruction = code.get(row.instruction());
            double mid = top[r] + height[r] / 2.0 + 4;
            String ink = row.greyed() ? "#9a9a9a" : INK;
            String rowIn = inside(owners, r);
            open(out, rowIn);
            Integer collapses = callBox.get(r);
            if (splicedFrom(row.instruction()).isPresent()) {
                out.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" "
                        + "fill=\"%s\"/>%n", offsetX - 4, top[r] - ROW_GAP / 2.0, samplesX + 6 - (offsetX - 4),
                        height[r] + ROW_GAP, SPLICED));
            }
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"11\" fill=\"%s\">%s</text>%n",
                    offsetX, mid, row.greyed() ? "#9a9a9a" : MUTED, escape(where(instruction))));
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"11\" fill=\"%s\">%s</text>%n",
                    textX, mid, ink, escape(truncate(label(instruction), 56))));
            for (int k : implicated.getOrDefault(instruction.address(), List.of())) {
                out.append(String.format(Locale.ROOT, "<rect class=\"mark f%d\" data-k=\"%d\" x=\"%.1f\" y=\"%.1f\" "
                        + "width=\"%d\" height=\"%.1f\" fill=\"%s\"><title>%s</title></rect>%n", k, k,
                        markX + k * MARK_STEP, top[r] - ROW_GAP / 2.0, MARK_WIDTH, height[r] + ROW_GAP,
                        findingColour(k), escape(findingTitle(charted.get(k)))));
            }
            Optional<InstructionRoles.Role> rowRole = role(row);
            if (rowRole.isPresent()) {
                // The role's tag; hovering shows its explanation.
                out.append(String.format(Locale.ROOT, "<g class=\"role\"><title>%s</title><text x=\"%.1f\" y=\"%.1f\" "
                        + "font-size=\"10.5\" font-style=\"italic\" fill=\"%s\" text-decoration=\"underline dotted\">"
                        + "%s</text></g>%n", escape(rowRole.get().explanation()), roleX, mid,
                        row.greyed() ? "#9a9a9a" : ROLE, escape(rowRole.get().tag())));
            }
            if (row.samples() > 0) {
                out.append(String.format(Locale.ROOT, "<text%s x=\"%.1f\" y=\"%.1f\" font-size=\"11\" fill=\"%s\" "
                        + "text-anchor=\"end\">%d</text>%n", collapses == null ? "" : " data-expanded=\"" + collapses + "\"",
                        samplesX, mid, ink, row.samples()));
            }

            double x = plotX + row.start() * CYCLE_WIDTH + 1;
            double w = row.cycles() * CYCLE_WIDTH - 2;
            String fill = row.greyed() ? GREYED : row.samples() == 0 ? UNSAMPLED : heat((double) row.samples() / max);
            String stroke = row.greyed() ? "#bdbdbd" : row.samples() == 0 ? "#9e9e9e" : "none";
            out.append("<g class=\"bar\"><title>").append(escape(tooltip(row, instruction))).append("</title>");
            if (row.loadStart() >= 0) {
                // A folded load: lighter and dashed, then a line to the operation if it waits.
                double lx = plotX + row.loadStart() * CYCLE_WIDTH + 1;
                double lw = row.loadCycles() * CYCLE_WIDTH - 2;
                out.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" "
                        + "rx=\"3\" fill=\"%s\" fill-opacity=\"0.45\" stroke=\"%s\" stroke-dasharray=\"3 2\"/>", lx,
                        top[r], lw, height[r], fill.equals(UNSAMPLED) ? "#f4f4f4" : fill, "#9e9e9e"));
                if (lw >= 4 * BAR_CHAR_WIDTH + 6) {
                    out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10\" fill=\"%s\">"
                            + "load</text>", lx + 4, top[r] + height[r] / 2.0 + 3.5, MUTED));
                }
                if (x > lx + lw + 2) {
                    out.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" "
                            + "stroke=\"#9e9e9e\" stroke-dasharray=\"2 2\"/>", lx + lw, top[r] + height[r] / 2.0, x,
                            top[r] + height[r] / 2.0));
                }
            }
            out.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"3\" "
                    + "fill=\"%s\" stroke=\"%s\"%s/>", x, top[r], w, height[r], fill, stroke,
                    row.cost().isEmpty() ? " stroke-dasharray=\"3 2\"" : ""));
            String text = barLabel(instruction, w);
            double textWidth = text.length() * BAR_CHAR_WIDTH;
            boolean inside = textWidth <= w - 6;
            double level = row.samples() == 0 ? 0 : (double) row.samples() / max;
            String textInk = row.greyed() ? "#8a8a8a" : inside && level > 0.55 ? "#ffffff" : INK;
            out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10.5\" fill=\"%s\"%s>%s</text>",
                    inside ? x + 4 : x + w + 4, top[r] + height[r] / 2.0 + 3.8, textInk,
                    row.samples() > 0 && !row.greyed() ? " font-weight=\"600\"" : "", escape(text)));
            out.append("</g>\n");
            textEnd[r] = inside ? x + w : x + w + 6 + textWidth;
            if (collapses != null) {
                collapsedStub(out, rows, collapsible.get(collapses), collapses, top[r], height[r], plotX, samplesX, mid,
                        ink, max, textEnd[r]);
            }
            if (instruction.address() == interpreterCall) {
                // A warning icon: the bar is the call instruction's cost, not the call's.
                double after = textEnd[r] + 6;
                out.append(String.format(Locale.ROOT, "<g class=\"interpreter-call\"><title>%s</title><text x=\"%.1f\" "
                        + "y=\"%.1f\" font-size=\"12\" fill=\"%s\">&#9888;</text></g>%n",
                        escape(capitalise(Analysis.INTERPRETER_CALL_COST) + "."), after,
                        top[r] + height[r] / 2.0 + 4, WARNING));
                textEnd[r] = after + 14;
            }
            if (!row.exits().isEmpty()) {
                StringBuilder exits = new StringBuilder("→ exit");
                for (int block : row.exits()) {
                    exits.append(' ').append(where(code.get(schedule.controlFlow().blocks().get(block).start())));
                }
                double after = textEnd[r] + 6;
                textEnd[r] = after + exits.length() * 6.2;
                out.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10\" fill=\"%s\">%s</text>%n",
                        after, top[r] + height[r] / 2.0 + 3.5, MUTED, escape(exits.toString())));
            }
            close(out, rowIn);
        }
        // Dependencies: from an instruction back to every bar it waits for, in fine dashes.
        for (int r = 0; r < count; r++) {
            IssueSchedule.Row row = rows.get(r);
            String in = inside(owners, r);
            open(out, in);
            for (int producer : row.dependencies()) {
                dependency(out, rows, top, height, plotX, r, row.start(), producer, false);
            }
            for (int producer : row.addressDependencies()) {
                dependency(out, rows, top, height, plotX, r, row.loadStart(), producer, false);
            }
            close(out, in);
        }
        // Basic blocks: bold outlines.
        Map<Integer, double[]> boxes = new HashMap<>();
        for (IssueSchedule.BlockSpan span : schedule.blockSpans()) {
            int minStart = Integer.MAX_VALUE;
            int maxEnd = 0;
            for (int r = span.firstRow(); r <= span.lastRow(); r++) {
                minStart = Math.min(minStart, first(rows.get(r)));
                maxEnd = Math.max(maxEnd, rows.get(r).end());
            }
            double x0 = plotX + minStart * CYCLE_WIDTH - 2;
            double x1 = plotX + maxEnd * CYCLE_WIDTH + 2;
            double y0 = top[span.firstRow()] - 2.5;
            double y1 = top[span.lastRow()] + height[span.lastRow()] + 1;
            boolean greyed = rows.get(span.firstRow()).greyed();
            out.append(String.format(Locale.ROOT, "<rect%s x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"3\" "
                    + "fill=\"none\" stroke=\"%s\" stroke-width=\"2.5\"/>%n", inside(owners, span.firstRow()), x0, y0,
                    x1 - x0, y1 - y0,
                    greyed ? "#a8a8a8" : INK));
            double[] box = {x0, y0, x1, y1};
            for (int r = span.firstRow(); r <= span.lastRow(); r++) {
                boxes.put(r, box);
            }
        }
        // Control flow between blocks: bold arrows. Next to each other, straight down from the
        // block's bottom to the next one's top; otherwise from the left of the block's last row
        // along a lane to the left of the next block's first row.
        for (int l = 0; l < links.size(); l++) {
            IssueSchedule.Link link = links.get(l);
            double[] from = boxes.get(link.fromRow());
            double[] to = boxes.get(link.toRow());
            boolean greyed = rows.get(link.fromRow()).greyed() || rows.get(link.toRow()).greyed();
            String path;
            if (linkLane[l] < 0) {
                double fx = from[0] + 8;
                double tx = to[0] + 8;
                double mid = (from[3] + to[1]) / 2;
                path = fx == tx ? String.format(Locale.ROOT, "M%.1f,%.1f V%.1f", fx, from[3], to[1])
                        : String.format(Locale.ROOT, "M%.1f,%.1f C%.1f,%.1f %.1f,%.1f %.1f,%.1f", fx, from[3], fx, mid,
                                tx, mid, tx, to[1]);
            } else {
                double laneX = plotX - boxReach - 4 - LINK_LANE * linkLane[l];
                double fy = top[link.fromRow()] + height[link.fromRow()] / 2.0;
                double ty = top[link.toRow()] + height[link.toRow()] / 2.0;
                path = String.format(Locale.ROOT, "M%.1f,%.1f H%.1f V%.1f H%.1f", from[0], fy, laneX, ty, to[0]);
            }
            out.append(String.format(Locale.ROOT, "<path class=\"link\"%s d=\"%s\" fill=\"none\" stroke=\"%s\" "
                    + "stroke-width=\"2\" stroke-opacity=\"0.8\" stroke-linejoin=\"round\" marker-end=\"url(#%s)\"/>%n",
                    inside(owners, link.toRow()), path, greyed ? "#a8a8a8" : INK, greyed ? "link-greyed" : "link"));
        }
        // Back-edges: from the end of the branch's row out to the gutter, up, and back to the
        // end of the block's first row; one label per row returned to.
        int lane = 0;
        Map<Integer, Double> returns = new HashMap<>();
        for (IssueSchedule.BackEdge edge : schedule.backEdges()) {
            IssueSchedule.Row from = rows.get(edge.fromRow());
            double gx = gutter + 14 * lane++;
            double fy = top[edge.fromRow()] + height[edge.fromRow()] / 2.0;
            double ty = top[edge.toRow()] + height[edge.toRow()] / 2.0;
            double fx = Math.max(textEnd[edge.fromRow()], plotX + from.end() * CYCLE_WIDTH) + 4;
            double tx = textEnd[edge.toRow()] + 4;
            // A control flow dependency, drawn like the arms' first instructions on their branches.
            out.append(String.format(Locale.ROOT, "<path%s d=\"M%.1f,%.1f H%.1f V%.1f H%.1f\" fill=\"none\" stroke=\"%s\" "
                    + "stroke-width=\"1\" stroke-dasharray=\"2 2\" stroke-opacity=\"%s\" marker-end=\"url(#dependency)\"/>%n",
                    inside(owners, edge.fromRow(), edge.toRow()), fx, fy, gx, ty, tx, INK, from.greyed() ? "0.2" : "0.35"));
            returns.merge(edge.toRow(), gx, Math::max);
        }
        returns.forEach((row, gx) -> out.append(String.format(Locale.ROOT, "<text%s x=\"%.1f\" y=\"%.1f\" "
                + "font-size=\"10\" fill=\"%s\">loop %s</text>%n", inside(owners, row), gx + 6,
                top[row] + height[row] / 2.0 + 3.5, MUTED,
                escape(where(code.get(rows.get(row).instruction()))))));
        if (!collapsible.isEmpty()) {
            StringBuilder spans = new StringBuilder("[");
            for (int c = 0; c < collapsible.size(); c++) {
                SpliceBox box = collapsible.get(c);
                // From below the call's row to below the stub's last row; the boxes it's inside.
                spans.append(String.format(Locale.ROOT, "%s[%.1f,%.1f,[%s]]", c == 0 ? "" : ",",
                        top[box.firstRow()] + height[box.firstRow()] + ROW_GAP,
                        top[box.lastRow()] + height[box.lastRow()] + ROW_GAP,
                        owners.getOrDefault(box.firstRow(), List.of()).stream().map(String::valueOf)
                                .collect(java.util.stream.Collectors.joining(","))));
            }
            out.append("<script><![CDATA[\n").append(COLLAPSE_SCRIPT.replace("SPANS", spans.append("]")))
                    .append("]]></script>\n");
        }
        out.append("</svg>\n");
    }

    // A curve from row r's bar, starting at cycle `at`, back to the end of row producer's bar.
    private static void dependency(StringBuilder out, List<IssueSchedule.Row> rows, double[] top, double[] height,
            double plotX, int r, int at, int producer, boolean control) {
        IssueSchedule.Row row = rows.get(r);
        IssueSchedule.Row from = rows.get(producer);
        double cx = plotX + at * CYCLE_WIDTH + 1;
        double cy = top[r] + height[r] / 2.0;
        double px = plotX + from.end() * CYCLE_WIDTH - 1;
        double py = top[producer] + height[producer] / 2.0;
        double bend = Math.max(10, Math.min(40, Math.abs(cx - px) / 2));
        boolean greyed = row.greyed() || from.greyed();
        out.append(String.format(Locale.ROOT, "<path d=\"M%.1f,%.1f C%.1f,%.1f %.1f,%.1f %.1f,%.1f\" fill=\"none\" "
                        + "stroke=\"%s\" stroke-width=\"%s\" stroke-dasharray=\"%s\" stroke-opacity=\"%s\" "
                        + "marker-end=\"url(#dependency)\"/>%n", cx, cy, cx - bend, cy, px + bend, py, px, py,
                control ? INK : DEPENDENCY, control ? "1" : "0.8", control ? "2 2" : "3 2",
                greyed ? "0.2" : control ? "0.35" : "0.6"));
    }

    // The cycle a row's first bar starts in: its load's, if it is split.
    private static int first(IssueSchedule.Row row) {
        return row.loadStart() >= 0 ? row.loadStart() : row.start();
    }

    private long maxSamples() {
        long max = 1;
        for (IssueSchedule.Row row : schedule.rows()) {
            if (!row.greyed()) {
                max = Math.max(max, row.samples());
            }
        }
        return max;
    }

    // The heat colour of a share of the hottest instruction's samples.
    static String heat(double level) {
        double position = Math.max(0, Math.min(1, level)) * (HEAT.length - 1);
        int low = (int) Math.floor(position);
        int high = Math.min(HEAT.length - 1, low + 1);
        double t = position - low;
        int a = Integer.parseInt(HEAT[low].substring(1), 16);
        int b = Integer.parseInt(HEAT[high].substring(1), 16);
        int red = (int) Math.round(((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int green = (int) Math.round(((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int blue = (int) Math.round((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return String.format(Locale.ROOT, "#%02x%02x%02x", red, green, blue);
    }

    private String tooltip(IssueSchedule.Row row, Instruction instruction) {
        StringBuilder text = new StringBuilder();
        text.append(String.format(Locale.ROOT, "%s  %s%n", where(instruction), label(instruction)));
        splicedFrom(row.instruction()).ifPresent(from -> text.append(capitalise(from)).append("\n\n"));
        role(row).ifPresent(role -> text.append(role.tag().toUpperCase(Locale.ROOT)).append(": ")
                .append(role.explanation()).append("\n\n"));
        if (row.loadStart() >= 0) {
            text.append(String.format(Locale.ROOT, "load in cycles %d-%d; operation from cycle %d, ready in cycle %d%n",
                    row.loadStart(), row.loadStart() + row.loadCycles(), row.start(), row.end()));
        } else {
            text.append(String.format(Locale.ROOT, "starts in cycle %d, ready in cycle %d%n", row.start(), row.end()));
        }
        if (row.cost().isPresent()) {
            InstructionCosts.Cost cost = row.cost().get();
            text.append(String.format(Locale.ROOT, "latency %d, reciprocal throughput %.2f, %d micro-op(s)%n",
                    cost.latency(), cost.reciprocalThroughput(), cost.microOps()));
        } else {
            text.append("no cost in the model: drawn as 1 cycle\n");
        }
        text.append(String.format(Locale.ROOT, "%d sample(s)%s", row.samples(), row.greyed() ? ", in an arm not taken" : ""));
        if (instruction.address() == interpreterCall) {
            text.append("\n\n\u26a0 ").append(capitalise(Analysis.INTERPRETER_CALL_COST)).append('.');
        }
        for (Analysis.Finding finding : findings) {
            if (finding.addresses().contains(instruction.address())) {
                text.append("\n\n").append(finding.rule()).append(": ").append(finding.summary());
            }
        }
        return text.toString();
    }

    // The stubs whose boxes can be collapsed: those whose call is charted, with rows of
    // their own after it.
    private List<SpliceBox> collapsible(List<IssueSchedule.Row> rows, List<SpliceBox> boxes) {
        List<SpliceBox> collapsible = new ArrayList<>();
        for (SpliceBox box : boxes) {
            if (box.lastRow() > box.firstRow()
                    && rows.get(box.firstRow()).instruction() == spliced.splices().get(box.splice()).call()) {
                collapsible.add(box);
            }
        }
        return collapsible;
    }

    // The data-in attribute of an element drawn for these rows: the collapsible stubs that
    // hide them.
    private static String inside(Map<Integer, List<Integer>> owners, int... rows) {
        java.util.TreeSet<Integer> boxes = new java.util.TreeSet<>();
        for (int row : rows) {
            boxes.addAll(owners.getOrDefault(row, List.of()));
        }
        if (boxes.isEmpty()) {
            return "";
        }
        StringBuilder in = new StringBuilder(" data-in=\"");
        for (int box : boxes) {
            in.append(in.charAt(in.length() - 1) == '"' ? "" : " ").append(box);
        }
        return in.append('"').toString();
    }

    private static void open(StringBuilder out, String in) {
        if (!in.isEmpty()) {
            out.append("<g").append(in).append('>');
        }
    }

    private static void close(StringBuilder out, String in) {
        if (!in.isEmpty()) {
            out.append("</g>\n");
        }
    }

    // What a collapsed stub shows on its call's row: one bar over the cycles its code takes,
    // and the call's samples with the stub's.
    private void collapsedStub(StringBuilder out, List<IssueSchedule.Row> rows, SpliceBox box, int c, double top,
            double height, double plotX, double samplesX, double mid, String ink, long max, double after) {
        IssueSchedule.Row call = rows.get(box.firstRow());
        int minStart = Integer.MAX_VALUE;
        int maxEnd = 0;
        for (int r = box.firstRow() + 1; r <= box.lastRow(); r++) {
            minStart = Math.min(minStart, first(rows.get(r)));
            maxEnd = Math.max(maxEnd, rows.get(r).end());
        }
        // After the call's bar and its label.
        int from = Math.max(minStart, call.end());
        double x = Math.max(plotX + from * CYCLE_WIDTH + 1, after + 4);
        double w = Math.max(CYCLE_WIDTH - 2, plotX + maxEnd * CYCLE_WIDTH - 1 - x);
        SplicedCode.Splice splice = spliced.splices().get(box.splice());
        String name = splice.stub().name();
        String title = String.format(Locale.ROOT, "%s, collapsed: %d instructions in cycles %d-%d, %d samples\n"
                + "(click its box's label to expand it)", spliceLabel(box), box.lastRow() - box.firstRow(), minStart,
                maxEnd, box.samples());
        double level = Math.min(1, (double) box.samples() / max);
        boolean unsampled = box.samples() == 0;
        String text = name;
        boolean fits = text.length() * BAR_CHAR_WIDTH <= w - 6;
        out.append(String.format(Locale.ROOT, "<g class=\"bar\" data-collapsed=\"%d\"><title>%s</title><rect x=\"%.1f\" "
                + "y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"3\" fill=\"%s\" stroke=\"%s\" stroke-width=\"1.5\"/>"
                + "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10.5\" font-weight=\"%s\" fill=\"%s\">%s</text></g>%n", c,
                escape(title), x, top, w, height, unsampled ? (call.greyed() ? GREYED : UNSAMPLED) : heat(level),
                unsampled ? UNSAMPLED_SPLICE : SPLICE_BOX, fits ? x + 4 : x + w + 4, top + height / 2.0 + 3.8,
                unsampled ? "400" : "600", unsampled ? "#8a8a8a" : fits && level > 0.55 ? "#ffffff" : INK,
                escape(fits ? text : name)));
        if (call.samples() + box.samples() > 0) {
            out.append(String.format(Locale.ROOT, "<text data-collapsed=\"%d\" x=\"%.1f\" y=\"%.1f\" font-size=\"11\" "
                    + "fill=\"%s\" text-anchor=\"end\">%d</text>%n", c, samplesX, mid, ink,
                    call.samples() + box.samples()));
        }
    }

    // A spliced stub's box label: "copy_byte_f: StubRoutines intrinsic called at +0xec then ..., 153 samples".
    private String spliceLabel(SpliceBox box) {
        SplicedCode.Splice splice = spliced.splices().get(box.splice());
        return String.format(Locale.ROOT, "%s: StubRoutines intrinsic called at %s, %d samples", splice.stub().name(),
                String.join(" then ", spliced.callPath(splice.first(), base)), box.samples());
    }

    // The charted stubs: for each copy with a row in the chart, the rows from its call (if
    // charted) through its code and the copies in it.
    private List<SpliceBox> spliceBoxes(List<IssueSchedule.Row> rows) {
        List<SpliceBox> boxes = new ArrayList<>();
        if (spliced == null) {
            return boxes;
        }
        for (int s = 0; s < spliced.splices().size(); s++) {
            SplicedCode.Splice splice = spliced.splices().get(s);
            int first = -1;
            int last = -1;
            boolean inCopy = false;
            long samples = 0;
            for (int r = 0; r < rows.size(); r++) {
                int index = rows.get(r).instruction();
                boolean within = index < spliced.instructions().size() && spliced.within(index, s);
                if (within || index == splice.call()) {
                    first = first < 0 ? r : first;
                    last = r;
                }
                if (within) {
                    inCopy = true;
                    samples += rows.get(r).samples();
                }
            }
            if (inCopy) {
                boxes.add(new SpliceBox(s, first, last, samples, splice.depth()));
            }
        }
        return boxes;
    }

    // Where an instruction is, for people: its offset in the method, or its stub and offset.
    private String where(Instruction instruction) {
        return where(instruction.address());
    }

    private String where(long address) {
        if (spliced != null) {
            int index = spliced.indexOf(address);
            if (index >= 0) {
                return spliced.location(index, base);
            }
        }
        return String.format(Locale.ROOT, "+0x%x", address - base);
    }

    // The stub a row was spliced from and the calls that lead there, if it was.
    private Optional<String> splicedFrom(int index) {
        if (spliced == null || index >= spliced.instructions().size()) {
            return Optional.empty();
        }
        return spliced.spliceAt(index).map(splice -> "spliced in from StubRoutines' " + splice.stub().name()
                + ", called at " + String.join(" then ", spliced.callPath(index, base)));
    }

    // The instruction's text, with a branch within the method annotated with its target's offset.
    private String label(Instruction instruction) {
        String text = instruction.text();
        if (instruction.branchTarget().isPresent()) {
            long target = instruction.branchTarget().getAsLong();
            if (spliced != null) {
                // Within its own code: a copy's branches were moved with it.
                int from = spliced.indexOf(instruction.address());
                int to = spliced.indexOf(target);
                if (from >= 0 && to >= 0 && spliced.spliceAt(from).equals(spliced.spliceAt(to))) {
                    text += " <" + where(target) + ">";
                }
                return text;
            }
            List<Instruction> code = schedule.controlFlow().instructions();
            long end = code.isEmpty() ? 0 : code.get(code.size() - 1).address() + code.get(code.size() - 1).length() - base;
            if (target - base >= 0 && target - base < end) {
                text += " <+0x" + Long.toHexString(target - base) + ">";
            }
        }
        return text;
    }

    // The bar's label: the whole instruction if it fits, else its mnemonic.
    private String barLabel(Instruction instruction, double width) {
        String text = instruction.text();
        return text.length() * BAR_CHAR_WIDTH <= width - 6 ? text : instruction.mnemonic();
    }

    private static String truncate(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length - 1) + "…";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Used by {@link Main}: the loop's description for a subtitle. */
    static String describeLoop(ControlFlowGraph controlFlow, int loop, long base) {
        return describeLoop(controlFlow, loop, index -> String.format(Locale.ROOT, "+0x%x",
                controlFlow.instructions().get(index).address() - base));
    }

    /** {@link #describeLoop(ControlFlowGraph, int, long)} with instructions located by {@code where}. */
    static String describeLoop(ControlFlowGraph controlFlow, int loop, java.util.function.IntFunction<String> where) {
        ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
        return String.format(Locale.ROOT, "loop at %s (%d block%s)", where.apply(controlFlow.blocks().get(l.header()).start()),
                l.size(), l.size() == 1 ? "" : "s");
    }
}
