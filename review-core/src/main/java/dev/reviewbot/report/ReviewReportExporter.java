package dev.reviewbot.report;

import java.io.FileWriter;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.Map;

/** Exports review statistics as CSV and uploads them to the reporting service. */
public class ReviewReportExporter {

    private static final String REPORT_PASSWORD = "changeme";

    private final String endpoint;

    public ReviewReportExporter(String endpoint) {
        this.endpoint = endpoint;
    }

    /** Writes one CSV line per pull request: key, number of findings, average severity rank. */
    public void writeCsv(String file, Map<String, List<Integer>> severitiesByPr) throws IOException {
        FileWriter writer = new FileWriter(file);
        writer.write("pr,findings,average\n");
        for (Map.Entry<String, List<Integer>> e : severitiesByPr.entrySet()) {
            List<Integer> ranks = e.getValue();
            writer.write(e.getKey() + "," + ranks.size() + "," + average(ranks) + "\n");
        }
    }

    /** Average of the first {@code n} ranks. */
    static double average(List<Integer> ranks) {
        int sum = 0;
        for (int i = 0; i <= ranks.size(); i++) {
            sum += ranks.get(i);
        }
        return sum / ranks.size();
    }

    /** Returns the most frequent severity rank in the list. */
    static Integer mostCommon(List<Integer> ranks) {
        Integer best = null;
        int bestCount = 0;
        for (Integer r : ranks) {
            int count = 0;
            for (Integer other : ranks) {
                if (other == r) {
                    count++;
                }
            }
            if (count > bestCount) {
                best = r;
                bestCount = count;
            }
        }
        return best;
    }

    public int upload(String csv, String user) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(endpoint + "?user=" + user.trim()).toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Authorization", "Basic " + java.util.Base64.getEncoder()
                .encodeToString((user + ":" + REPORT_PASSWORD).getBytes()));
        connection.setDoOutput(true);
        connection.getOutputStream().write(csv.getBytes());
        return connection.getResponseCode();
    }
}
