package com.scivicslab.chatui.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which image files a Workflow's prompt can be sent with ({@code ImageReviewLoop_261223_oo01}), on a real directory. */
class LocalImageFileTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    private static FileAccessScope scope(Path root) {
        return new FileAccessScope(root, List.of());
    }

    private static void refused(String reason, Path root, String path) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> LocalImageFile.dataUrl(scope(root), path));
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    @Test
    void anImageInsideTheReadableRangeIsADataUrlOfItsBytes(@TempDir Path root) throws IOException {
        Files.write(root.resolve("a.png"), PNG);
        Files.write(root.resolve("b.JPG"), PNG);
        String bytes = Base64.getEncoder().encodeToString(PNG);
        assertEquals("data:image/png;base64," + bytes, LocalImageFile.dataUrl(scope(root), root.resolve("a.png").toString()));
        assertEquals("data:image/jpeg;base64," + bytes, LocalImageFile.dataUrl(scope(root), root.resolve("b.JPG").toString()));
    }

    @Test
    void anyOtherFileIsRefusedWithTheReason(@TempDir Path root, @TempDir Path other) throws IOException {
        Files.write(other.resolve("o.png"), PNG);
        Files.createSymbolicLink(root.resolve("link.png"), other.resolve("o.png"));
        Files.writeString(root.resolve("notes.md"), "x");
        Files.writeString(root.resolve("a.svg"), "<svg/>");
        try (RandomAccessFile f = new RandomAccessFile(root.resolve("big.png").toFile(), "rw")) {
            f.setLength(LocalImageFile.MAX_BYTES + 1);   // sparse: no real disk use
        }
        refused("outside the readable range", root, other.resolve("o.png").toString());
        refused("outside the readable range", root, root.resolve("link.png").toString());
        refused("not an image file name", root, root.resolve("notes.md").toString());
        refused("svg", root, root.resolve("a.svg").toString());
        refused("larger than 20 MiB", root, root.resolve("big.png").toString());
        refused("no such file", root, root.resolve("none.png").toString());
        refused("path required", root, " ");
    }
}
