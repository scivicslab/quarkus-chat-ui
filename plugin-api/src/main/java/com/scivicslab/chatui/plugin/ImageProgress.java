package com.scivicslab.chatui.plugin;

/**
 * One step of a graph an {@link ImageBackend} is running.
 *
 * @param step        the steps done so far, from 1
 * @param steps       the steps of the sampler that reports
 * @param previewPath the absolute path of the latest preview image, or {@code null} when the server sent none yet
 */
public record ImageProgress(int step, int steps, String previewPath) { }
