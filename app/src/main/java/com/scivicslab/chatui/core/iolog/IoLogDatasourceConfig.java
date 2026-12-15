package com.scivicslab.chatui.core.iolog;

import io.smallrye.config.ConfigSourceInterceptor;
import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Gives the named datasource {@code iolog} the URL of the I/O log DB ({@link IoLogDbUrl}), built from the same settings
 * {@link IoLogStore} reads, unless the URL is set explicitly. A plain property expression cannot append the port to the
 * path and absolutize it the way the store does.
 */
public class IoLogDatasourceConfig implements ConfigSourceInterceptor {

    static final String URL_KEY = "quarkus.datasource.iolog.jdbc.url";
    static final String URL_KEY_QUOTED = "quarkus.datasource.\"iolog\".jdbc.url";

    private static final String IOLOG_DB_PATH = "chat-ui.iolog.db-path";
    private static final String IOLOG_COMPRESS = "chat-ui.iolog.compress";
    private static final String HTTP_PORT = "quarkus.http.port";

    // The defaults IoLogStore declares for the same properties.
    private static final String DEFAULT_IOLOG_DB_PATH = "chat-ui-iolog";
    private static final int DEFAULT_PORT = 8080;
    private static final boolean DEFAULT_COMPRESS = true;

    @Override
    public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
        ConfigValue value = context.proceed(name);
        if (value != null || !isUrlKey(name)) return value;
        String path = valueOf(context, IOLOG_DB_PATH);
        String port = valueOf(context, HTTP_PORT);
        String compress = valueOf(context, IOLOG_COMPRESS);
        String url = IoLogDbUrl.forPort(path == null ? DEFAULT_IOLOG_DB_PATH : path,
                port == null ? DEFAULT_PORT : Integer.parseInt(port),
                compress == null ? DEFAULT_COMPRESS : Boolean.parseBoolean(compress));
        return ConfigValue.builder().withName(name).withValue(url).build();
    }

    @Override
    public Iterator<String> iterateNames(ConfigSourceInterceptorContext context) {
        List<String> names = new ArrayList<>();
        context.iterateNames().forEachRemaining(names::add);
        if (!names.contains(URL_KEY_QUOTED) && !names.contains(URL_KEY)) names.add(URL_KEY_QUOTED);
        return names.iterator();
    }

    /** @return the stripped value, or {@code null} when it is not set or blank */
    private static String valueOf(ConfigSourceInterceptorContext context, String key) {
        ConfigValue v = context.proceed(key);
        return v == null || v.getValue() == null || v.getValue().isBlank() ? null : v.getValue().strip();
    }

    static boolean isUrlKey(String name) {
        return URL_KEY.equals(name) || URL_KEY_QUOTED.equals(name);
    }
}
