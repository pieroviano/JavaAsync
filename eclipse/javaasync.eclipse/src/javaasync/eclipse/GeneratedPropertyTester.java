package javaasync.eclipse;

import org.eclipse.core.expressions.PropertyTester;
import org.eclipse.core.resources.IFile;

/** The property {@code javaasync.eclipse.generated} of a resource: a Java file that JavaAsync generated. */
public class GeneratedPropertyTester extends PropertyTester {

    @Override
    public boolean test(Object receiver, String property, Object[] args, Object expectedValue) {
        return receiver instanceof IFile file && GeneratedFiles.isInGeneratedFolder(file.getProjectRelativePath())
                && GeneratedFiles.sourceName(file) != null;
    }
}
