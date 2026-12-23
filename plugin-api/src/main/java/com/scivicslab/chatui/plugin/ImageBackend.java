package com.scivicslab.chatui.plugin;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A computer that makes images from a graph ({@code ImageBackendComfyUi_261223_oo01}), beside the LLM providers.
 *
 * <p>A graph is a template in the image server's own API form, JSON, holding {@code {{name}}} placeholders. The
 * backend fills them from {@code values} ({@link GraphTemplate}), sends the graph, reports its progress, and saves what
 * the graph made into {@code outDir}. A value an image placeholder takes may be an absolute path of a local file; the
 * backend puts that file where its server reads input images first.</p>
 */
public interface ImageBackend {

    /** @return a short identifier, e.g. {@code comfyui} */
    String id();

    /**
     * Runs one graph to the end. Blocks the calling thread until the graph is done or fails.
     *
     * @param graphTemplate the graph, JSON with {@code {{name}}} placeholders
     * @param values        the values of the placeholders, by name
     * @param outDir        where the images it made are saved; created when absent
     * @param progress      told each step the server reports, with the latest preview if the server sent one
     * @return the absolute paths of the images it made, in the server's order; never empty
     * @throws Exception when the server refused the graph, failed in it, or could not be reached
     */
    List<Path> generate(String graphTemplate, Map<String, String> values, Path outDir,
                        Consumer<ImageProgress> progress) throws Exception;
}
