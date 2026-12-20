package javaasync.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;

/** The command "Open Source": opens the {@code .jasync} file of a generated Java file, at the line that matches the cursor. */
public class OpenSourceHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) {
        CommandSupport.Active active = CommandSupport.active(event, false);
        if (active == null) {
            return null;
        }
        CommandSupport.background("JavaAsync: open the source", monitor -> {
            GeneratedCommands.Location location = GeneratedCommands.sourceLocation(active.file(), active.line());
            if (location == null) {
                Notifications.warning("Cannot find the source of " + active.file().getName() + ".");
                return;
            }
            GeneratedCommands.revealLater(location);
        });
        return null;
    }
}
