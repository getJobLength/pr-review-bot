package dev.reviewbot.diff;

import java.util.List;

/** A single {@code @@ -a,b +c,d @@} block. */
public record Hunk(int oldStart, int oldCount, int newStart, int newCount, String header, List<DiffLine> lines) {

    public Hunk {
        lines = List.copyOf(lines);
        header = header == null ? "" : header;
    }

    public String headerLine() {
        return "@@ -" + oldStart + "," + oldCount + " +" + newStart + "," + newCount + " @@" + (header.isEmpty() ? "" : " " + header);
    }
}
