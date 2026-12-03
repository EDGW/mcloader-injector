package com.kako.chan.mcloader.injector.bridge;

import java.net.URL;

/** Shared stderr logging, visible to the agent and isolated processors without dependencies. */
public final class InjectorLog {
    public static final String PREFIX = "[mcloader-injector] ";
    public static final String EVENT_PREFIX = "[mcloader-injector:event] ";
    public static final int ERROR = 0;
    public static final int INFO = 1;
    public static final int DEBUG = 2;
    private static volatile int level = ERROR;
    private static volatile boolean events = false;

    private InjectorLog() {}

    /** Receives the level already parsed by the agent, keeping structured events disabled. */
    public static void configure(int value) {
        configure(value, false);
    }

    /** Receives the log level and event subscription flag already parsed by the agent. */
    public static void configure(int value, boolean enableEvents) {
        level = value;
        events = enableEvents;
    }

    public static boolean isEventsEnabled() {
        return events;
    }

    public static boolean isInfoEnabled() {
        return level >= INFO;
    }

    public static boolean isDebugEnabled() {
        return level >= DEBUG;
    }

    public static void error(String message) {
        System.err.println(PREFIX + "ERROR " + message);
    }

    public static void info(String message) {
        if (level >= INFO) System.err.println(PREFIX + "INFO " + message);
    }

    public static void debug(String message) {
        if (isDebugEnabled()) System.err.println(PREFIX + "DEBUG " + message);
    }

    /** Describes only address rewriting, not connection or download completion. */
    public static void rewrite(URL source, URL target) {
        if (isDebugEnabled()) debug("rewrite " + address(source) + " -> " + address(target));
    }

    /** Logs successful recovery to a later source after an earlier candidate failed. */
    public static void fallback(String failedSource, String chosenSource, URL originalUrl, String reason) {
        if (isInfoEnabled()) {
            info("fallback " + failedSource + " -> " + chosenSource + " for " + address(originalUrl) + " (" + reason + ")");
        }
    }

    static void eventDownload(String source, URL originalUrl, URL targetUrl) {
        if (!events) return;
        StringBuilder json = new StringBuilder(160)
                .append("{\"type\":\"download\",\"source\":\"")
                .append(escapeJson(source))
                .append("\",\"url\":\"")
                .append(escapeJson(address(originalUrl)))
                .append("\",\"target\":\"")
                .append(escapeJson(address(targetUrl)))
                .append("\"}");
        System.err.println(EVENT_PREFIX + json);
    }

    static void eventFallback(String fromSource, String toSource, URL originalUrl, URL targetUrl, String reason) {
        if (!events) return;
        StringBuilder json = new StringBuilder(192)
                .append("{\"type\":\"fallback\",\"from\":\"")
                .append(escapeJson(fromSource))
                .append("\",\"to\":\"")
                .append(escapeJson(toSource))
                .append("\",\"url\":\"")
                .append(escapeJson(address(originalUrl)))
                .append("\",\"target\":\"")
                .append(escapeJson(address(targetUrl)))
                .append("\",\"reason\":\"")
                .append(escapeJson(reason))
                .append("\"}");
        System.err.println(EVENT_PREFIX + json);
    }

    static String address(URL url) {
        StringBuilder address = new StringBuilder(url.getProtocol()).append("://").append(url.getHost());
        if (url.getPort() != -1) address.append(':').append(url.getPort());
        return address.append(url.getPath()).toString();
    }

    private static String escapeJson(String value) {
        int length = value.length();
        int firstSpecial = -1;
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\') {
                firstSpecial = i;
                break;
            }
        }
        if (firstSpecial < 0) return value;
        StringBuilder escaped = new StringBuilder(length + 16);
        escaped.append(value, 0, firstSpecial);
        for (int i = firstSpecial; i < length; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    escaped.append("\\\"");
                    break;
                case '\\':
                    escaped.append("\\\\");
                    break;
                case '\b':
                    escaped.append("\\b");
                    break;
                case '\f':
                    escaped.append("\\f");
                    break;
                case '\n':
                    escaped.append("\\n");
                    break;
                case '\r':
                    escaped.append("\\r");
                    break;
                case '\t':
                    escaped.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        escaped.append("\\u00");
                        escaped.append( Character.forDigit((c >> 4) & 0xF, 16));
                        escaped.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        escaped.append(c);
                    }
                    break;
            }
        }
        return escaped.toString();
    }
}
