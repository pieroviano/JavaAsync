package javaasync.grammar;

import java.util.ArrayList;
import java.util.List;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.ParseTreeWalker;

/** Test helper: parses a compilation unit and collects syntax errors. */
final class Parsing {

    final JavaAsyncParser.CompilationunitContext tree;
    final List<String> errors = new ArrayList<>();

    private Parsing(String source) {
        BaseErrorListener listener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line,
                                    int charPositionInLine, String msg, RecognitionException e) {
                errors.add(line + ":" + charPositionInLine + " " + msg);
            }
        };
        JavaAsyncLexer lexer = new JavaAsyncLexer(CharStreams.fromString(source));
        lexer.removeErrorListeners();
        lexer.addErrorListener(listener);
        JavaAsyncParser parser = new JavaAsyncParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(listener);
        tree = parser.compilationunit();
    }

    static Parsing parse(String source) {
        return new Parsing(source);
    }

    static Parsing parseClean(String source) {
        Parsing p = new Parsing(source);
        if (!p.errors.isEmpty()) {
            throw new AssertionError("Unexpected syntax errors: " + p.errors);
        }
        return p;
    }

    /** All nodes of the given type, in source order. */
    <T extends ParseTree> List<T> find(Class<T> type) {
        List<T> found = new ArrayList<>();
        new ParseTreeWalker().walk(new JavaAsyncParserBaseListener() {
            @Override
            public void enterEveryRule(org.antlr.v4.runtime.ParserRuleContext ctx) {
                if (type.isInstance(ctx)) {
                    found.add(type.cast(ctx));
                }
            }
        }, tree);
        return found;
    }
}
