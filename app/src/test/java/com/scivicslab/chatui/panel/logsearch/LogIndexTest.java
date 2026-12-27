package com.scivicslab.chatui.panel.logsearch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the index does after the machine was started again: its files are not forced to the disk, so a crash can damage them. */
class LogIndexTest {

    @TempDir
    Path dir;

    private String url;

    @BeforeEach
    void anIndexWrittenBeforeTheMachineWasStartedAgain() throws Exception {
        url = "jdbc:h2:" + dir.resolve("log");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE logs (id BIGINT AUTO_INCREMENT PRIMARY KEY, timestamp TIMESTAMP, label VARCHAR(255), message CLOB)");
            s.execute("INSERT INTO logs (timestamp, label, message) VALUES (CURRENT_TIMESTAMP, 'turn1/question', 'a whale')");
            assertTrue(new LogIndex(url, "first boot").catchUp(c, 60_000).complete());
        }
        assertFalse(segments().isEmpty());
    }

    private List<Path> segments() throws Exception {
        try (Stream<Path> files = Files.list(LogIndex.pathFor(url))) {
            return files.filter(f -> f.getFileName().toString().endsWith(".cfs")).toList();
        }
    }

    private void whaleIsFoundAfterTheNextBoot() throws Exception {
        LogIndex index = new LogIndex(url, "second boot");
        try (Connection c = DriverManager.getConnection(url)) {
            assertEquals(new LogIndex.Progress(1, 1, true), index.catchUp(c, 60_000));
        }
        assertEquals(List.of(1L), index.search(List.of("whale"), 10).ids());
    }

    @Test
    void aFileThatDidNotGetToTheDiskWholeMakesTheIndexStartAnew() throws Exception {
        for (Path file : segments()) {
            try (FileChannel f = FileChannel.open(file, StandardOpenOption.WRITE)) {
                f.truncate(f.size() / 2);
            }
        }
        whaleIsFoundAfterTheNextBoot();
    }

    @Test
    void soDoesAFileWithOtherContents() throws Exception {
        for (Path file : segments()) {
            byte[] bytes = Files.readAllBytes(file);
            for (int i = bytes.length / 4; i < bytes.length / 2; i++) bytes[i] = 0;
            Files.write(file, bytes);
        }
        whaleIsFoundAfterTheNextBoot();
    }

    @Test
    void soDoesAFileThatIsMissing() throws Exception {
        for (Path file : segments()) Files.delete(file);
        whaleIsFoundAfterTheNextBoot();
    }

    @Test
    void anIndexInOrderIsKept() throws Exception {
        FileTime written = FileTime.fromMillis(1_000_000_000_000L);
        List<Path> before = segments();
        for (Path file : before) Files.setLastModifiedTime(file, written);
        whaleIsFoundAfterTheNextBoot();
        assertEquals(before, segments());
        for (Path file : before) assertEquals(written, Files.getLastModifiedTime(file));
    }
}
