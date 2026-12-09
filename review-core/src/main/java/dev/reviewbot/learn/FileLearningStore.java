package dev.reviewbot.learn;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** One JSON file per repository: {@code <dir>/<platform>/<owner>/<repo>.json}. The default store for the server. */
public class FileLearningStore implements LearningStore {

    private final Path dir;
    private final ObjectMapper mapper;

    public FileLearningStore(Path dir, ObjectMapper mapper) {
        this.dir = dir;
        this.mapper = mapper;
    }

    @Override
    public synchronized List<Learning> list(PullRequestHost host, PrRef ref) {
        Path file = file(host, ref);
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            return mapper.readValue(file.toFile(), new TypeReference<List<Learning>>() {});
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read learnings from " + file, e);
        }
    }

    @Override
    public synchronized Learning add(PullRequestHost host, PrRef ref, Learning learning) {
        Learning stored = new Learning(Learning.newId(), learning.text(), learning.path(), learning.author(), learning.source());
        List<Learning> all = new ArrayList<>(list(host, ref));
        all.add(stored);
        write(file(host, ref), all);
        return stored;
    }

    @Override
    public synchronized boolean remove(PullRequestHost host, PrRef ref, String id) {
        List<Learning> all = new ArrayList<>(list(host, ref));
        boolean removed = all.removeIf(l -> l.id().equalsIgnoreCase(id));
        if (removed) {
            write(file(host, ref), all);
        }
        return removed;
    }

    private Path file(PullRequestHost host, PrRef ref) {
        return dir.resolve(safe(host.platform())).resolve(safe(ref.owner())).resolve(safe(ref.repo()) + ".json");
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^\\.+", "_");
    }

    private void write(Path file, List<Learning> all) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), all);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write learnings to " + file, e);
        }
    }
}
