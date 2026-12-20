package javaasync.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;

/** The command "Show Output": opens the JavaAsync console. */
public class ShowOutputHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) {
        JavaAsyncConsole.show();
        return null;
    }
}
