package com.scivicslab.chatui.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * Reads an image file of this machine, for the browser to show ({@code LocalImageInAnswer_260904_oo01}) or for a
 * model to look at ({@code ImageReviewLoop_261223_oo01}). Both read the same range, {@link FileAccessScope}'s read
 * roots, and refuse the same files, so neither is a way round the other.
 */
public final class LocalImageFile {

    /** The largest file read. A picture a conversation draws is far smaller; a bigger file is refused. */
    public static final long MAX_BYTES = 20L * 1024 * 1024;

    private static final String SVG = "image/svg+xml";

    /**
     * The image types, by file-name extension. A fixed list rather than a probe of the bytes: an extension the list
     * does not name is refused rather than guessed at.
     */
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "png", "image/png",
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "gif", "image/gif",
            "webp", "image/webp",
            "svg", SVG);

    private LocalImageFile() { }

    /** An image file's bytes and their content type. */
    public record Image(byte[] bytes, String contentType) { }

    /** Why a file is not read; {@link #status()} is the HTTP status that says the same. */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final int status;

        Refused(int status, String reason) {
            super(reason);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /**
     * Reads the image at {@code path}.
     *
     * @param scope the readable range, or {@code null} for none
     * @param path  an absolute path on this machine, or a path relative to the write directory
     * @throws Refused 400 when the path is missing, starts with {@code ~}, or is not an image's name, 403 when it lies
     *                 outside the readable range, 404 when there is no such file, 413 when it is over {@link #MAX_BYTES}
     */
    public static Image read(FileAccessScope scope, String path) {
        if (path == null || path.isBlank()) throw new Refused(400, "path required");
        if (path.startsWith("~")) {
            throw new Refused(400, "a path starting with ~ is not supported; write the absolute path");
        }
        String contentType = contentTypeOf(path);
        if (contentType == null) throw new Refused(400, "not an image file name");
        if (scope == null) throw new Refused(403, "outside the readable range");

        Path real;
        try {
            Path given = Path.of(path);
            // A relative path is taken from the write directory, the same as for the read tool.
            real = (given.isAbsolute() ? given : scope.writeRoot().resolve(given)).toRealPath();
        } catch (InvalidPathException e) {
            throw new Refused(400, "invalid path");
        } catch (IOException e) {
            throw new Refused(404, "no such file");
        }
        if (!Files.isRegularFile(real)) throw new Refused(404, "no such file");
        if (!scope.canRead(real)) {
            throw new Refused(403, "outside the readable range: " + scope.describeReadRoots());
        }
        try {
            if (Files.size(real) > MAX_BYTES) {
                throw new Refused(413, "the image is larger than " + (MAX_BYTES / (1024 * 1024)) + " MiB");
            }
            return new Image(Files.readAllBytes(real), contentType);
        } catch (IOException e) {
            throw new Refused(404, "could not read the file");
        }
    }

    /**
     * Reads the image at {@code path} as a data URL, the form an image attached to a prompt has. An svg is refused:
     * the models that look at images take pictures made of pixels.
     *
     * @throws Refused as {@link #read} does, and for an svg; the reason names the path
     */
    public static String dataUrl(FileAccessScope scope, String path) {
        String given = path == null ? "" : path.strip();
        try {
            if (SVG.equals(contentTypeOf(given))) throw new Refused(400, "an svg cannot be sent to a model");
            Image image = read(scope, given);
            return "data:" + image.contentType() + ";base64," + Base64.getEncoder().encodeToString(image.bytes());
        } catch (Refused e) {
            throw new Refused(e.status(), "cannot send the image '" + given + "': " + e.getMessage());
        }
    }

    /** @return the content type for the file name's extension, or {@code null} for any other name */
    public static String contentTypeOf(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) return null;
        return CONTENT_TYPES.get(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }
}
