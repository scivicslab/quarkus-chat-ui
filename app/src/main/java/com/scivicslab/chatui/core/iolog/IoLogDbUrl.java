package com.scivicslab.chatui.core.iolog;

import java.nio.file.Path;

/**
 * The JDBC URL of an instance's one H2 file. The I/O log store ({@code H2LogStore}) opens the file with exactly this URL,
 * and so does the datasource {@code iolog} that the other tables of the instance (Suggest prompt, prompt lists) go
 * through: in one process the two then share one open database (OneH2PerPortAndPromptListSaveLoad_261215_oo01).
 */
public final class IoLogDbUrl {

    private IoLogDbUrl() {
    }

    /**
     * @param dbPathForPort the database path with the instance's HTTP port appended, without the {@code .mv.db} suffix;
     *                      a relative path is taken from the working directory
     * @param compress      lossless MVStore compression of newly written data
     * @return the URL
     */
    public static String of(String dbPathForPort, boolean compress) {
        return "jdbc:h2:" + Path.of(dbPathForPort).toAbsolutePath() + ";AUTO_SERVER=TRUE"
                + (compress ? ";COMPRESS=TRUE" : "");
    }

    /**
     * @param dbPath   the value of {@code chat-ui.iolog.db-path}, without the port
     * @param port     the instance's HTTP port, which {@link IoLogStore} appends to the path
     * @param compress the value of {@code chat-ui.iolog.compress}
     * @return the URL
     */
    public static String forPort(String dbPath, int port, boolean compress) {
        return of(dbPath + "-" + port, compress);
    }
}
