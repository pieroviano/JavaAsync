package javaasync.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;

/** The command "Regenerate All": the server generates the Java of all {@code .jasync} files again. */
public class RegenerateAllHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) {
        CommandSupport.background("JavaAsync: generating Java", monitor -> {
            JavaAsyncApi.GenerateAllResult result = GeneratedCommands.regenerateAll(monitor);
            String message = GeneratedCommands.describe(result);
            if (result.failed > 0) {
                Notifications.warning(message);
            } else {
                Notifications.info(message);
            }
        });
        return null;
    }
}
