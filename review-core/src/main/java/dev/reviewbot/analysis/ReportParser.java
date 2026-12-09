package dev.reviewbot.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.review.Category;
import dev.reviewbot.review.Severity;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Reads static analysis reports: SARIF 2.1 (any tool), Checkstyle XML, PMD XML and SpotBugs XML. The format is
 * detected from the content.
 */
public final class ReportParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ReportParser() {}

    /** @throws IllegalArgumentException when the content is not a supported report */
    public static List<AnalyzerFinding> parse(String content) {
        String trimmed = content == null ? "" : content.stripLeading();
        if (trimmed.startsWith("{")) {
            return sarif(trimmed);
        }
        if (trimmed.startsWith("<")) {
            Element root = xml(trimmed).getDocumentElement();
            return switch (root.getTagName()) {
                case "checkstyle" -> checkstyle(root);
                case "pmd" -> pmd(root);
                case "BugCollection" -> spotbugs(root);
                default -> throw new IllegalArgumentException("Unsupported XML report <" + root.getTagName() + ">");
            };
        }
        throw new IllegalArgumentException("Not a SARIF, Checkstyle, PMD or SpotBugs report");
    }

    // ---------------------------------------------------------------- SARIF

    static List<AnalyzerFinding> sarif(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid SARIF: " + e.getMessage(), e);
        }
        if (!root.has("runs")) {
            throw new IllegalArgumentException("Not a SARIF report (no runs)");
        }
        List<AnalyzerFinding> list = new ArrayList<>();
        for (JsonNode run : root.path("runs")) {
            String tool = run.path("tool").path("driver").path("name").asText("SARIF");
            for (JsonNode result : run.path("results")) {
                JsonNode location = result.path("locations").path(0).path("physicalLocation");
                String uri = location.path("artifactLocation").path("uri").asText("");
                if (uri.isEmpty()) {
                    continue;
                }
                String rule = result.path("ruleId").asText("");
                String level = result.path("level").asText("warning").toLowerCase(Locale.ROOT);
                Severity severity = switch (level) {
                    case "error" -> Severity.MAJOR;
                    case "note", "none" -> Severity.NIT;
                    default -> Severity.MINOR;
                };
                list.add(new AnalyzerFinding(tool, rule, stripFileScheme(uri), location.path("region").path("startLine").asInt(0),
                        severity, categoryFor(tool + " " + rule), result.path("message").path("text").asText("")));
            }
        }
        return list;
    }

    private static String stripFileScheme(String uri) {
        String u = uri.startsWith("file://") ? uri.substring("file://".length()) : uri;
        return java.net.URLDecoder.decode(u.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- Checkstyle

    static List<AnalyzerFinding> checkstyle(Element root) {
        List<AnalyzerFinding> list = new ArrayList<>();
        NodeList files = root.getElementsByTagName("file");
        for (int i = 0; i < files.getLength(); i++) {
            Element file = (Element) files.item(i);
            NodeList errors = file.getElementsByTagName("error");
            for (int j = 0; j < errors.getLength(); j++) {
                Element e = (Element) errors.item(j);
                String source = e.getAttribute("source");
                String rule = source.contains(".") ? source.substring(source.lastIndexOf('.') + 1) : source;
                rule = rule.endsWith("Check") ? rule.substring(0, rule.length() - "Check".length()) : rule;
                Severity severity = "error".equals(e.getAttribute("severity")) ? Severity.MINOR : Severity.NIT;
                list.add(new AnalyzerFinding("Checkstyle", rule, file.getAttribute("name"), intAttr(e, "line"), severity,
                        Category.STYLE, e.getAttribute("message")));
            }
        }
        return list;
    }

    // ---------------------------------------------------------------- PMD

    static List<AnalyzerFinding> pmd(Element root) {
        List<AnalyzerFinding> list = new ArrayList<>();
        NodeList files = root.getElementsByTagName("file");
        for (int i = 0; i < files.getLength(); i++) {
            Element file = (Element) files.item(i);
            NodeList violations = file.getElementsByTagName("violation");
            for (int j = 0; j < violations.getLength(); j++) {
                Element v = (Element) violations.item(j);
                int priority = intAttr(v, "priority");
                Severity severity = priority <= 2 && priority > 0 ? Severity.MAJOR : priority == 3 ? Severity.MINOR : Severity.NIT;
                String ruleset = v.getAttribute("ruleset").toLowerCase(Locale.ROOT);
                Category category = ruleset.contains("security") ? Category.SECURITY
                        : ruleset.contains("error") ? Category.BUG
                        : ruleset.contains("performance") ? Category.PERFORMANCE
                        : ruleset.contains("style") ? Category.STYLE : Category.MAINTAINABILITY;
                list.add(new AnalyzerFinding("PMD", v.getAttribute("rule"), file.getAttribute("name"),
                        intAttr(v, "beginline"), severity, category, v.getTextContent()));
            }
        }
        return list;
    }

    // ---------------------------------------------------------------- SpotBugs

    static List<AnalyzerFinding> spotbugs(Element root) {
        List<AnalyzerFinding> list = new ArrayList<>();
        NodeList bugs = root.getElementsByTagName("BugInstance");
        for (int i = 0; i < bugs.getLength(); i++) {
            Element bug = (Element) bugs.item(i);
            Element line = primarySourceLine(bug);
            if (line == null || line.getAttribute("sourcepath").isEmpty()) {
                continue;
            }
            int priority = intAttr(bug, "priority");
            Severity severity = priority == 1 ? Severity.MAJOR : priority == 2 ? Severity.MINOR : Severity.NIT;
            String cat = bug.getAttribute("category");
            Category category = switch (cat) {
                case "SECURITY", "MALICIOUS_CODE" -> Category.SECURITY;
                case "CORRECTNESS", "MT_CORRECTNESS", "BAD_PRACTICE" -> Category.BUG;
                case "PERFORMANCE" -> Category.PERFORMANCE;
                case "STYLE" -> Category.STYLE;
                default -> Category.MAINTAINABILITY;
            };
            String message = text(bug, "LongMessage");
            if (message.isEmpty()) {
                message = text(bug, "ShortMessage");
            }
            list.add(new AnalyzerFinding("SpotBugs", bug.getAttribute("type"), line.getAttribute("sourcepath"),
                    intAttr(line, "start"), severity, category, message.isEmpty() ? bug.getAttribute("type") : message));
        }
        return list;
    }

    /** The bug's own SourceLine (direct child), else the first primary one, else the first. */
    private static Element primarySourceLine(Element bug) {
        Element first = null;
        NodeList lines = bug.getElementsByTagName("SourceLine");
        for (int i = 0; i < lines.getLength(); i++) {
            Element l = (Element) lines.item(i);
            if (l.getParentNode() == bug) {
                return l;
            }
            if ("true".equals(l.getAttribute("primary")) && first == null) {
                first = l;
            }
        }
        return first != null ? first : lines.getLength() > 0 ? (Element) lines.item(0) : null;
    }

    // ---------------------------------------------------------------- helpers

    static Category categoryFor(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        if (t.contains("secur") || t.contains("injection") || t.contains("xss") || t.contains("cwe")) {
            return Category.SECURITY;
        }
        if (t.contains("perf")) {
            return Category.PERFORMANCE;
        }
        if (t.contains("style") || t.contains("format") || t.contains("naming")) {
            return Category.STYLE;
        }
        return Category.MAINTAINABILITY;
    }

    private static String text(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().strip();
    }

    private static int intAttr(Element e, String name) {
        try {
            return Integer.parseInt(e.getAttribute(name).strip());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** Parses XML with external entities and DTDs disabled (reports may come from untrusted pull request code). */
    private static Document xml(String content) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            DocumentBuilder builder = f.newDocumentBuilder();
            builder.setErrorHandler(null);
            return builder.parse(new InputSource(new StringReader(content)));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new IllegalArgumentException("Invalid XML report: " + e.getMessage(), e);
        }
    }
}
