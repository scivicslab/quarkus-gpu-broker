package com.scivicslab.gpubroker.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;

import org.jboss.logging.Logger;

/**
 * The reading of the configuration file that {@link LiveConfig} hands out, and the rule for when to read it
 * again. A plain object: {@code LiveConfig} wraps it in an actor, so {@link #current} runs one call at a time and
 * the three fields below need no lock and no {@code volatile}.
 *
 * <p>The file is looked at on every call by its modification time and size, and parsed only when either has
 * changed. A file that fails to parse after a good reading is ignored and the last good reading kept: a
 * half-written file must not reset every node to its default.</p>
 */
final class ConfigFile {

    private static final Logger LOG = Logger.getLogger(ConfigFile.class);
    private static final String ABSENT = "absent";

    private final Path file;
    private final BrokerConfig startup;

    /** The latest good reading, or null before the first call. */
    private LiveConfig.Snapshot lastGood;
    /** The modification time and size of the file when {@link #lastGood} was settled. */
    private String stamp = "";
    /** Whether the previous attempt failed, so a persistent failure is logged once, not every call. */
    private boolean lastReadFailed;

    ConfigFile(Path file, BrokerConfig startup) {
        this.file = file;
        this.startup = startup;
    }

    /** The tables to use now. */
    LiveConfig.Snapshot current() {
        String now = stampOf(file);
        LiveConfig.Snapshot held = lastGood;
        if (held != null && now.equals(stamp)) {
            return held;
        }
        if (ABSENT.equals(now)) {
            // Never read: use the startup copy. Read before: keep the reading (the file can be
            // missing for an instant while a mounted directory is swapped).
            if (held == null) {
                held = fromStartup();
                lastGood = held;
            }
            stamp = now;
            return held;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            LiveConfig.Snapshot read = LiveConfig.parse(reader, startup.nodes());
            boolean changed = held != null;
            lastGood = read;
            stamp = now;
            lastReadFailed = false;
            if (changed) {
                LOG.infof("reloaded %s: %d capabilities, %d generation limits, %d image-input entries, "
                        + "%d background submitters", file, read.capabilities().size(),
                        read.generationLimits().size(), read.imageInput().size(),
                        read.backgroundSubmitters().size());
            }
            return read;
        } catch (IOException | RuntimeException e) {
            if (!lastReadFailed) {
                LOG.warnf(e, "could not read %s; keeping the previous tables", file);
                lastReadFailed = true;
            }
            // The same unreadable bytes are not tried again on every call; a new write changes the stamp.
            stamp = now;
            if (held == null) {
                held = fromStartup();
                lastGood = held;
            }
            return held;
        }
    }

    private LiveConfig.Snapshot fromStartup() {
        return new LiveConfig.Snapshot(startup.capabilities(), startup.generationLimits(), startup.imageInput(),
                new HashSet<>(startup.backgroundSubmitters().orElse(List.of())), startup.nodes());
    }

    private static String stampOf(Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return attributes.lastModifiedTime().toMillis() + ":" + attributes.size();
        } catch (IOException e) {
            return ABSENT;
        }
    }
}
