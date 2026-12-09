package dev.reviewbot.context;

import dev.reviewbot.diff.DiffLine;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.diff.Hunk;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Heuristically finds names of functions, methods and types whose definitions were added or changed. */
public final class SymbolExtractor {

    private static final List<Pattern> DEFINITIONS = List.of(
            // class / interface / enum / record / struct / trait / type
            Pattern.compile("\\b(?:class|interface|enum|record|struct|trait|object|type)\\s+([A-Z][A-Za-z0-9_]{2,})"),
            // def / fun / func / function / fn
            Pattern.compile("\\b(?:def|fun|func|function|fn)\\s+(?:\\([^)]*\\)\\s*)?([A-Za-z_][A-Za-z0-9_]{2,})\\s*[(<]"),
            // Java/C#/TS-style method declarations: modifiers/return type then name(
            Pattern.compile("^\\s*(?:(?:public|protected|private|static|final|abstract|synchronized|async|override|virtual|internal)\\s+)+[\\w<>\\[\\],.? ]*?\\b([a-zA-Z_][A-Za-z0-9_]{2,})\\s*\\("),
            // const foo = (...) => / export const foo = function
            Pattern.compile("\\b(?:const|let|var)\\s+([A-Za-z_][A-Za-z0-9_]{2,})\\s*=\\s*(?:async\\s*)?(?:\\([^)]*\\)\\s*=>|function)"));

    private static final Set<String> STOP = Set.of("main", "toString", "equals", "hashCode", "get", "set", "run", "init",
            "test", "setUp", "tearDown", "constructor", "render", "apply", "call", "build", "value", "values", "string",
            "for", "while", "if", "switch", "return", "new", "this");

    private SymbolExtractor() {}

    public static Set<String> changedSymbols(List<FileDiff> files, int max) {
        Set<String> result = new LinkedHashSet<>();
        for (FileDiff file : files) {
            for (Hunk hunk : file.hunks()) {
                for (DiffLine line : hunk.lines()) {
                    if (line.type() == DiffLine.Type.CONTEXT) {
                        continue;
                    }
                    for (Pattern p : DEFINITIONS) {
                        Matcher m = p.matcher(line.text());
                        while (m.find()) {
                            String name = m.group(1);
                            if (!STOP.contains(name)) {
                                result.add(name);
                                if (result.size() >= max) {
                                    return result;
                                }
                            }
                        }
                    }
                }
            }
        }
        return result;
    }
}
