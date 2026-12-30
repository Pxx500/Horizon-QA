package com.gtnewhorizons.horizonqa.live.inspect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.message.Message;

import com.github.bsideup.jabel.Desugar;

/** Formats on the logging thread so messages and exceptions cannot pin a test class loader. */
public final class RunLogBuffer extends AbstractAppender implements AutoCloseable {

    private static final int MAX_TRACE_LINES = 20;
    private final Deque<String> lines = new ArrayDeque<>();
    private long written;
    private Logger root;

    public RunLogBuffer() {
        super("hqa-live", null, null, true);
    }

    public void attach() {
        root = (Logger) LogManager.getRootLogger();
        start();
        root.addAppender(this);
    }

    @Override
    public void append(LogEvent event) {
        String prefix = "[" + event.getLevel() + "] " + event.getLoggerName() + ": ";
        Message message = event.getMessage();
        String formatted = String.valueOf(message == null ? null : message.getFormattedMessage());
        for (String line : formatted.split("\\R")) {
            add(prefix + line);
        }
        Throwable thrown = event.getThrown();
        if (thrown != null) {
            String[] trace = ExceptionUtils.getStackTrace(thrown)
                .split("\\R", MAX_TRACE_LINES + 1);
            for (int i = 0; i < Math.min(trace.length, MAX_TRACE_LINES); i++) {
                if (!trace[i].isEmpty()) add(trace[i]);
            }
        }
    }

    synchronized void add(String line) {
        if (lines.size() == 500) lines.removeFirst();
        lines.addLast(line);
        written++;
    }

    public synchronized void clear() {
        lines.clear();
    }

    @Desugar
    record Tail(long cursor, List<String> lines) {}

    synchronized Tail tail() {
        return new Tail(written, new ArrayList<>(lines));
    }

    @Override
    public void close() {
        if (root != null) root.removeAppender(this);
        stop();
        clear();
    }
}
