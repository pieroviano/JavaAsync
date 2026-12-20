package javaasync.eclipse;

import java.util.List;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IRegion;
import org.eclipse.jface.text.ITextViewer;
import org.eclipse.jface.text.templates.DocumentTemplateContext;
import org.eclipse.jface.text.templates.GlobalTemplateVariables;
import org.eclipse.jface.text.templates.Template;
import org.eclipse.jface.text.templates.TemplateBuffer;
import org.eclipse.jface.text.templates.TemplateContext;
import org.eclipse.jface.text.templates.TemplateContextType;
import org.eclipse.jface.text.templates.TemplateCompletionProcessor;
import org.eclipse.jface.text.templates.TemplateException;
import org.eclipse.jface.text.templates.TemplateVariableResolver;
import org.eclipse.swt.graphics.Image;

/** Offers the snippets of the VS Code extension as code templates in the Generic Editor of .jasync files. */
public class JasyncTemplateProcessor extends TemplateCompletionProcessor {

    private static TemplateContextType contextType;
    private static List<Template> templates;

    public static synchronized TemplateContextType contextType() {
        if (contextType == null) {
            TemplateContextType type = new TemplateContextType(SnippetTemplates.CONTEXT_TYPE_ID, "JavaAsync");
            type.addResolver(new GlobalTemplateVariables.Cursor());
            type.addResolver(new EmptyVariable());
            contextType = type;
        }
        return contextType;
    }

    public static synchronized List<Template> templates() {
        if (templates == null) {
            templates = SnippetTemplates.load();
        }
        return templates;
    }

    /** A placeholder without a default text: it starts empty, the user types into it. */
    static final class EmptyVariable extends TemplateVariableResolver {
        EmptyVariable() {
            super(SnippetTemplates.EMPTY_VARIABLE, "A value to type");
        }

        @Override
        protected String resolve(TemplateContext context) {
            return "";
        }

        @Override
        protected boolean isUnambiguous(TemplateContext context) {
            return false;
        }
    }

    @Override
    protected TemplateContextType getContextType(ITextViewer viewer, IRegion region) {
        return contextType();
    }

    @Override
    protected Template[] getTemplates(String contextTypeId) {
        return SnippetTemplates.CONTEXT_TYPE_ID.equals(contextTypeId) ? templates().toArray(new Template[0])
                : new Template[0];
    }

    @Override
    protected Image getImage(Template template) {
        return null;
    }

    @Override
    protected TemplateContext createContext(ITextViewer viewer, IRegion region) {
        return new IndentingContext(contextType(), viewer.getDocument(), region.getOffset(), region.getLength());
    }

    /** Indents the lines after the first like the line where the template goes. */
    public static final class IndentingContext extends DocumentTemplateContext {
        public IndentingContext(TemplateContextType type, IDocument document, int offset, int length) {
            super(type, document, offset, length);
        }

        @Override
        public TemplateBuffer evaluate(Template template) throws BadLocationException, TemplateException {
            IDocument document = getDocument();
            int line = document.getLineOfOffset(getStart());
            int lineStart = document.getLineOffset(line);
            int end = lineStart;
            while (end < getStart() && Character.isWhitespace(document.getChar(end))) {
                end++;
            }
            String indent = document.get(lineStart, end - lineStart);
            String delimiter = document.getLineDelimiter(line);
            String pattern = template.getPattern().replace("\n", (delimiter == null ? "\n" : delimiter) + indent);
            return super.evaluate(new Template(template.getName(), template.getDescription(),
                    template.getContextTypeId(), pattern, template.isAutoInsertable()));
        }
    }
}
