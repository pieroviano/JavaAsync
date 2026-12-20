package javaasync.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;

/** The command "Show Generated Java": saves the {@code .jasync} file, which generates it, and opens the Java at the matching line. */
public class ShowGeneratedJavaHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) {
        CommandSupport.Active active = CommandSupport.active(event, true);
        if (active == null || !"jasync".equals(active.file().getFileExtension())) {
            Notifications.info("Open a .jasync file first.");
            return null;
        }
        CommandSupport.background("JavaAsync: show the generated Java", monitor -> {
            GeneratedCommands.Location location = GeneratedCommands.generatedLocation(active.file(), active.line());
            if (location == null) {
                Notifications.warning("No generated Java for this file. It may have errors (see Problems), "
                        + "or it is not in a JavaAsync source folder.");
                return;
            }
            // Opened on purpose: the redirect of generated files must not replace it by its source.
            GeneratedRedirect.suppress(location.file());
            GeneratedFiles.fireShown(location.file());
            GeneratedCommands.revealLater(location);
        });
        return null;
    }
}
