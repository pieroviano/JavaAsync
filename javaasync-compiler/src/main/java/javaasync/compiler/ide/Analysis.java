package javaasync.compiler.ide;

import java.util.List;
import java.util.Optional;
import javaasync.compiler.semantic.EditorSession;

/**
 * The result of {@link Workspace#analyze}: the problems of one document, and questions about positions in it.
 * Positions are character offsets in the text that was analyzed, which is {@link #text()}.
 *
 * <p>The answers are valid for that text only. Questions about positions may be asked until the next call that
 * changes the workspace's class path; they do not see later edits. All calls are serialized with the workspace's.
 */
public final class Analysis {

    private final Object lock;
    private final String uri;
    private final String text;
    private final List<Problem> problems;
    private final EditorSession session;
    private final EditorSession.Unit unit;
    private final Throwable failure;

    Analysis(Object lock, String uri, String text, List<Problem> problems, EditorSession session,
             EditorSession.Unit unit, Throwable failure) {
        this.lock = lock;
        this.uri = uri;
        this.text = text;
        this.problems = List.copyOf(problems);
        this.session = session;
        this.unit = unit;
        this.failure = failure;
    }

    public String uri() {
        return uri;
    }

    /** The text that was analyzed. */
    public String text() {
        return text;
    }

    /**
     * All problems of the document, ordered by position: syntax errors from the parser, errors in the use of
     * {@code async} and {@code await}, and errors from javac in the code that parsed.
     */
    public List<Problem> problems() {
        return problems;
    }

    public boolean hasErrors() {
        return problems.stream().anyMatch(p -> p.diagnostic().isError());
    }

    /**
     * Set if javac, or JavaAsync, failed on this input, in which case the semantic answers are missing. It is a
     * bug to report; the problems of the parser are still there.
     */
    public Optional<Throwable> failure() {
        return Optional.ofNullable(failure);
    }

    /** The declaration that the name at {@code offset} refers to or declares. */
    public Optional<ElementInfo> elementAt(int offset) {
        synchronized (lock) {
            return session == null ? Optional.empty() : session.elementAt(unit, offset);
        }
    }

    /** The type of the innermost expression that contains {@code offset}; for {@code await e}, the awaited type. */
    public Optional<TypeInfo> typeAt(int offset) {
        synchronized (lock) {
            return session == null ? Optional.empty() : session.typeAt(unit, offset);
        }
    }

    /** The names that are visible at {@code offset}. */
    public Optional<ScopeInfo> scopeAt(int offset) {
        synchronized (lock) {
            return session == null ? Optional.empty() : session.scopeAt(unit, offset);
        }
    }
}
