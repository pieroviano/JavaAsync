/*
 * Derived from grammars-v4 java/java/Java/JavaParserBase.java (BSD licence, see UPSTREAM.md).
 * JavaAsync additions: ASYNC/AWAIT in IsNotIdentifierAssign, and the await-context predicates.
 */
package javaasync.grammar;

import java.util.List;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.RuleContext;
import org.antlr.v4.runtime.TokenStream;

public abstract class JavaAsyncParserBase extends Parser {

    protected JavaAsyncParserBase(TokenStream input) {
        super(input);
    }

    public boolean DoLastRecordComponent() {
        ParserRuleContext ctx = this.getContext();
        if (!(ctx instanceof JavaAsyncParser.RecordComponentListContext)) {
            return true;
        }
        List<JavaAsyncParser.RecordComponentContext> rcs =
                ((JavaAsyncParser.RecordComponentListContext) ctx).recordComponent();
        int count = rcs.size();
        for (int c = 0; c < count; ++c) {
            if (rcs.get(c).ELLIPSIS() != null && c + 1 < count) {
                return false;
            }
        }
        return true;
    }

    public boolean IsNotIdentifierAssign() {
        switch (this._input.LA(1)) {
            case JavaAsyncParser.IDENTIFIER:
            case JavaAsyncParser.MODULE:
            case JavaAsyncParser.OPEN:
            case JavaAsyncParser.REQUIRES:
            case JavaAsyncParser.EXPORTS:
            case JavaAsyncParser.OPENS:
            case JavaAsyncParser.TO:
            case JavaAsyncParser.USES:
            case JavaAsyncParser.PROVIDES:
            case JavaAsyncParser.WHEN:
            case JavaAsyncParser.WITH:
            case JavaAsyncParser.TRANSITIVE:
            case JavaAsyncParser.YIELD:
            case JavaAsyncParser.SEALED:
            case JavaAsyncParser.PERMITS:
            case JavaAsyncParser.RECORD:
            case JavaAsyncParser.VAR:
            case JavaAsyncParser.ASYNC:
            case JavaAsyncParser.AWAIT:
            case JavaAsyncParser.ON:
                break;
            default:
                return true;
        }
        return this._input.LA(2) != JavaAsyncParser.ASSIGN;
    }

    /** {@code await} is the await operator: the parser is inside the body of an {@code async} method. */
    public boolean isAwaitKeyword() {
        return isInAsyncMethodBody(getContext());
    }

    /** The {@code on} clause of {@code await e on x} whose await is {@code await}, or null. */
    public static JavaAsyncParser.AwaitOnExpressionContext onClauseOf(JavaAsyncParser.AwaitExpressionContext await) {
        return await.parent instanceof JavaAsyncParser.AwaitOnExpressionContext on && on.expression(0) == await
                ? on : null;
    }

    /** {@code await} is an ordinary identifier: the parser is not inside the body of an {@code async} method. */
    public boolean isAwaitIdentifier() {
        return !isAwaitKeyword();
    }

    /**
     * Whether {@code ctx} lies in the body of an {@code async} method or of an {@code async} lambda; the nearest
     * enclosing async body wins. An ordinary lambda inside one counts as inside it, so that a misplaced
     * {@code await} gets a semantic diagnostic rather than a parse error. A nested type body (anonymous, local or
     * member class) starts a new, non-async context.
     *
     * <p>Uses only the parent chain, which exists while the parser predicts, so it is safe in semantic predicates.
     */
    public static boolean isInAsyncMethodBody(RuleContext ctx) {
        for (RuleContext c = ctx; c != null; c = c.parent) {
            if (c instanceof JavaAsyncParser.MethodBodyContext) {
                return isAsyncMember(c);
            }
            if (c instanceof JavaAsyncParser.LambdaBodyContext
                    && c.parent instanceof JavaAsyncParser.LambdaExpressionContext lambda && lambda.ASYNC() != null) {
                return true;
            }
            if (isTypeBody(c)) {
                return false;
            }
        }
        return false;
    }

    /** Whether the member declaration enclosing {@code ctx} (e.g. a method) carries the {@code async} modifier. */
    public static boolean isAsyncMember(RuleContext ctx) {
        for (RuleContext c = ctx; c != null; c = c.parent) {
            if (c instanceof JavaAsyncParser.InterfaceMethodDeclarationContext
                    && hasAsyncInterfaceMethodModifier(
                            ((JavaAsyncParser.InterfaceMethodDeclarationContext) c).interfaceMethodModifier())) {
                return true;
            }
            if (c instanceof JavaAsyncParser.GenericInterfaceMethodDeclarationContext
                    && hasAsyncInterfaceMethodModifier(
                            ((JavaAsyncParser.GenericInterfaceMethodDeclarationContext) c).interfaceMethodModifier())) {
                return true;
            }
            if (c instanceof JavaAsyncParser.ClassBodyDeclarationContext) {
                return hasAsyncModifier(((JavaAsyncParser.ClassBodyDeclarationContext) c).modifier());
            }
            if (c instanceof JavaAsyncParser.InterfaceBodyDeclarationContext) {
                return hasAsyncModifier(((JavaAsyncParser.InterfaceBodyDeclarationContext) c).modifier());
            }
            if (isTypeBody(c)) {
                return false;
            }
        }
        return false;
    }

    public static boolean hasAsyncModifier(List<JavaAsyncParser.ModifierContext> modifiers) {
        for (JavaAsyncParser.ModifierContext m : modifiers) {
            if (m.classOrInterfaceModifier() != null && m.classOrInterfaceModifier().ASYNC() != null) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasAsyncInterfaceMethodModifier(List<JavaAsyncParser.InterfaceMethodModifierContext> modifiers) {
        for (JavaAsyncParser.InterfaceMethodModifierContext m : modifiers) {
            if (m.ASYNC() != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTypeBody(RuleContext c) {
        return c instanceof JavaAsyncParser.ClassBodyContext
                || c instanceof JavaAsyncParser.InterfaceBodyContext
                || c instanceof JavaAsyncParser.EnumDeclarationContext
                || c instanceof JavaAsyncParser.RecordBodyContext
                || c instanceof JavaAsyncParser.AnnotationTypeBodyContext;
    }
}
