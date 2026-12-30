package com.gtnewhorizons.horizonqa.report;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Publishes reports and test artifacts from temporary files in the destination directory. */
public final class AtomicReportWriter {

    interface TempFileWriter {

        void write(Path tempFile) throws IOException;
    }

    interface MoveOperation {

        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    private AtomicReportWriter() {}

    /** Publishes a UTF-8 JSON artifact only after the entire file has been written. */
    public static void writeJson(File outputFile, String json) throws IOException {
        writeBytes(outputFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
    }

    /** Publishes a complete binary artifact in the destination directory. */
    public static void writeBytes(Path target, byte[] bytes) throws IOException {
        write(target, tmp -> Files.write(tmp, bytes), AtomicReportWriter::move);
    }

    /** Publishes a new UTF-8 file atomically without overwriting an existing destination. */
    public static void writeNew(Path target, String content) throws IOException {
        write(
            target,
            tmp -> Files.write(tmp, content.getBytes(StandardCharsets.UTF_8)),
            (source, dest, options) -> { moveExclusive(source, dest); });
    }

    /** Moves a file into an absent destination, retrying transient Windows sharing locks. */
    public static void moveExclusive(Path source, Path target) throws IOException {
        for (int delay = 5;; delay *= 2) {
            if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
            try {
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException locked) {
                if (delay > 80) throw locked;
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException stopped) {
                    Thread.currentThread()
                        .interrupt();
                    locked.addSuppressed(stopped);
                    throw locked;
                }
            }
        }
    }

    static void write(File outputFile, TempFileWriter writer) throws IOException {
        write(outputFile.toPath(), writer, AtomicReportWriter::move);
    }

    static void write(Path target, TempFileWriter writer, MoveOperation mover) throws IOException {
        Path absoluteTarget = target.toAbsolutePath();
        Path parent = absoluteTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path tempFile = tempFileFor(absoluteTarget);
        try {
            writer.write(tempFile);
            moveAtomically(tempFile, absoluteTarget, mover);
        } catch (IOException e) {
            cleanupTempFile(tempFile, e);
            throw e;
        }
    }

    private static Path tempFileFor(Path target) throws IOException {
        Path parent = target.getParent();
        Path fileName = target.getFileName();
        if (parent == null || fileName == null) {
            throw new IOException("Missing report output file name: " + target);
        }
        return parent.resolve(fileName + "." + UUID.randomUUID() + ".tmp");
    }

    private static void moveAtomically(Path tempFile, Path target, MoveOperation mover) throws IOException {
        try {
            mover.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            mover.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void move(Path source, Path target, CopyOption... options) throws IOException {
        Files.move(source, target, options);
    }

    private static void cleanupTempFile(Path tempFile, IOException original) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException cleanupError) {
            original.addSuppressed(cleanupError);
        }
    }
}
