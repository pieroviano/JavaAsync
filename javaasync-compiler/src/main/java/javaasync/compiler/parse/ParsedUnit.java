package javaasync.compiler.parse;

import java.util.ArrayList;
import java.util.List;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.SourceFile;
import javaasync.grammar.JavaAsyncLexer;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParserBase;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.DefaultErrorStrategy;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;

/** A parsed compilation unit, with its token stream (for source-preserving rewriting) and syntax errors. */
public final class ParsedUnit {

    private final SourceFile source;
    private final CommonTokenStream tokens;
    private final JavaAsyncParser.CompilationunitContext tree;
    private final List<Diagnostic> syntaxErrors = new ArrayList<>();

    private ParsedUnit(SourceFile source) {
        this.source = source;
        BaseErrorListener listener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line,
                                    int charPositionInLine, String msg, RecognitionException e) {
                String hint = "";
                if (isNearAwait(offendingSymbol)) {
                    boolean inAsync = recognizer instanceof Parser p
                            && JavaAsyncParserBase.isInAsyncMethodBody(p.getContext());
                    hint = inAsync ? " ('await' must be followed by the expression to await)"
                            : " ('await' is only valid inside the body of an async method)";
                }
                syntaxErrors.add(Diagnostic.error(DiagnosticCode.SYNTAX, source.name(), line,
                        charPositionInLine + 1, msg + hint));
            }
        };
        JavaAsyncLexer lexer = new JavaAsyncLexer(CharStreams.fromString(source.text(), source.name()));
        lexer.removeErrorListeners();
        lexer.addErrorListener(listener);
        tokens = new CommonTokenStream(lexer);
        JavaAsyncParser parser = new JavaAsyncParser(tokens);
        parser.removeErrorListeners();
        // Two stages, as the ANTLR documentation recommends: the fast SLL prediction gives the tree of correct
        // input (the same as full LL); input with errors is parsed again with full LL to report the errors.
        parser.getInterpreter().setPredictionMode(PredictionMode.SLL);
        parser.setErrorHandler(new BailErrorStrategy());
        JavaAsyncParser.CompilationunitContext parsed;
        try {
            parsed = parser.compilationunit();
        } catch (ParseCancellationException e) {
            tokens.seek(0);
            parser.reset();
            parser.addErrorListener(listener);
            parser.setErrorHandler(new DefaultErrorStrategy());
            parser.getInterpreter().setPredictionMode(PredictionMode.LL);
            parsed = parser.compilationunit();
        }
        tree = parsed;
    }

    public static ParsedUnit parse(SourceFile source) {
        return new ParsedUnit(source);
    }

    public SourceFile source() {
        return source;
    }

    public CommonTokenStream tokens() {
        return tokens;
    }

    public JavaAsyncParser.CompilationunitContext tree() {
        return tree;
    }

    public List<Diagnostic> syntaxErrors() {
        return List.copyOf(syntaxErrors);
    }

    /** The error is at an {@code await} token or at the token right after one. */
    private boolean isNearAwait(Object offendingSymbol) {
        if (!(offendingSymbol instanceof Token t)) {
            return false;
        }
        if (t.getType() == JavaAsyncLexer.AWAIT) {
            return true;
        }
        for (int i = t.getTokenIndex() - 1; i >= 0; i--) {
            Token previous = tokens.get(i);
            if (previous.getChannel() == Token.DEFAULT_CHANNEL) {
                return previous.getType() == JavaAsyncLexer.AWAIT;
            }
        }
        return false;
    }
}
