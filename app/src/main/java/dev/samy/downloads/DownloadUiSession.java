// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Process-local coordinator; all public UI state methods run on the main executor.
 * The only persistent authority is the engine's journal, never a queued UI command.
 */
final class DownloadUiSession {
    enum Work { READ, SOURCE, FOLDER, EXTRACT, SHRINK, CLOSE }
    enum Action { SOURCE, FOLDER, EXTRACT, SHRINK, RESUME, CLOSE, RETRY }
    enum Level { INFO, STOPPED, JOURNAL }

    interface Task { void run() throws Exception; }
    interface Journal { Properties load() throws Exception; }

    static final class Message {
        final Level level;
        final String text;

        Message(Level level, String text) {
            this.level = level;
            this.text = text.length() > 600 ? text.substring(0, 600) + "…" : text;
        }
    }

    static final class State {
        final Work working;
        final List<Message> messages;
        private final Properties checkpoint;
        private final EnumSet<Action> visible;

        State(Work working, Properties checkpoint, List<Message> messages) {
            this.working = working;
            this.checkpoint = checkpoint == null ? null : copy(checkpoint);
            this.messages = Collections.unmodifiableList(messages);
            if (checkpoint == null) {
                visible = EnumSet.of(Action.RETRY);
            } else if (checkpoint.isEmpty()) {
                visible = EnumSet.of(Action.SOURCE);
            } else {
                switch (checkpoint.getProperty("phase", "")) {
                    case "FILE": visible = EnumSet.of(Action.FOLDER, Action.CLOSE); break;
                    case "NEXT":
                    case "OUTPUT": visible = EnumSet.of(Action.EXTRACT, Action.CLOSE); break;
                    case "VERIFIED": visible = EnumSet.of(Action.SHRINK, Action.CLOSE); break;
                    case "CUT_INTENT": visible = EnumSet.of(Action.RESUME); break;
                    case "DONE": visible = EnumSet.of(Action.CLOSE); break;
                    default: visible = EnumSet.of(Action.RETRY); break;
                }
            }
        }

        boolean shows(Action action) { return visible.contains(action); }
        boolean allows(Action action) { return working == null && shows(action); }
        boolean isReadable() { return checkpoint != null; }
        Properties checkpoint() { return checkpoint == null ? new Properties() : copy(checkpoint); }
    }

    private static final int LOG_LIMIT = 36;
    private final Executor worker;
    private final Executor main;
    private final Journal journal;
    private final ArrayDeque<Message> messages = new ArrayDeque<>();
    private final LinkedHashSet<Consumer<State>> observers = new LinkedHashSet<>();
    private Properties checkpoint;
    private Work working;

    DownloadUiSession(Executor worker, Executor main, Journal journal) {
        this.worker = worker;
        this.main = main;
        this.journal = journal;
    }

    State state() { return new State(working, checkpoint, new ArrayList<>(messages)); }

    void observe(Consumer<State> observer) {
        observers.add(observer);
        observer.accept(state());
    }

    void removeObserver(Consumer<State> observer) { observers.remove(observer); }

    boolean refresh() { return submit(Work.READ, () -> {}); }

    boolean submit(Work work, Task task) {
        if (working != null) return false;
        working = work;
        notifyObservers();
        try {
            worker.execute(() -> {
                try {
                    task.run();
                } catch (Exception failure) {
                    post(Level.STOPPED, describe(failure));
                }
                try {
                    Properties loaded = copy(journal.load());
                    main.execute(() -> finish(loaded));
                } catch (Exception failure) {
                    post(Level.JOURNAL, describe(failure));
                    main.execute(() -> finish(null));
                }
            });
        } catch (RuntimeException unavailable) {
            add(Level.STOPPED, describe(unavailable));
            finish(null);
        }
        return true;
    }

    /** May be called from the worker. No reference to an Activity is retained. */
    void note(String text) { post(Level.INFO, text); }

    /** May be called from the worker. */
    void clearMessages() {
        main.execute(() -> {
            messages.clear();
            notifyObservers();
        });
    }

    private void post(Level level, String text) {
        main.execute(() -> {
            add(level, text);
            notifyObservers();
        });
    }

    private void add(Level level, String text) {
        if (messages.size() == LOG_LIMIT) messages.removeFirst();
        messages.addLast(new Message(level, text));
    }

    private void finish(Properties loaded) {
        checkpoint = loaded;
        working = null;
        notifyObservers();
    }

    private void notifyObservers() {
        State state = state();
        for (Consumer<State> observer : new ArrayList<>(observers)) observer.accept(state);
    }

    private static Properties copy(Properties original) {
        Properties copy = new Properties();
        copy.putAll(original);
        return copy;
    }

    private static String describe(Exception failure) {
        String message = failure.getMessage();
        return message == null || message.isEmpty() ? failure.getClass().getSimpleName() : message;
    }
}
