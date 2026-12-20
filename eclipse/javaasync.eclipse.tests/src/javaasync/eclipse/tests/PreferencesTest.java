package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import javaasync.eclipse.JavaAsyncPreferencePage;
import javaasync.eclipse.Preferences;
import org.eclipse.jface.preference.IPreferenceNode;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.PlatformUI;
import org.junit.After;
import org.junit.Test;

public class PreferencesTest {

    @After
    public void reset() {
        for (String key : Preferences.DEFAULTS.keySet()) {
            Preferences.set(key, null);
        }
    }

    @Test
    public void defaultsAreThoseOfTheVsCodeExtension() {
        assertEquals("", Preferences.getString(Preferences.JDK_HOME));
        assertEquals("", Preferences.getString(Preferences.SERVER_VMARGS));
        assertEquals(300, Preferences.getInt(Preferences.SERVER_DEBOUNCE));
        assertTrue(Preferences.getBoolean(Preferences.GENERATE_ON_SAVE));
        assertTrue(Preferences.getBoolean(Preferences.INJECT_BEFORE_LAUNCH));
        assertEquals("auto", Preferences.getString(Preferences.OPEN_SOURCE_WHEN_STOPPED));
        assertTrue(Preferences.getBoolean(Preferences.ADD_TO_SOURCE_PATHS));
        assertTrue(Preferences.getBoolean(Preferences.REDIRECT_GENERATED));
        assertTrue(Preferences.getBoolean(Preferences.VERSION_CHECK));
        assertEquals("off", Preferences.getString(Preferences.TRACE_SERVER));
    }

    @Test
    public void aSetValueWinsAndRemovingItRestoresTheDefault() {
        Preferences.set(Preferences.SERVER_DEBOUNCE, 42);
        Preferences.set(Preferences.REDIRECT_GENERATED, false);
        assertEquals(42, Preferences.getInt(Preferences.SERVER_DEBOUNCE));
        assertFalse(Preferences.getBoolean(Preferences.REDIRECT_GENERATED));
        Preferences.set(Preferences.SERVER_DEBOUNCE, null);
        assertEquals(300, Preferences.getInt(Preferences.SERVER_DEBOUNCE));
    }

    @Test
    public void splitsVmArgumentsAtSpacesAndKeepsQuotedOnesTogether() {
        assertEquals(List.of("-Xmx1g", "-Dkey=a b", "-ea"), Preferences.splitArguments("  -Xmx1g \"-Dkey=a b\"  -ea "));
        assertEquals(List.of(), Preferences.splitArguments("   "));
    }

    @Test
    public void thePreferencePageIsRegisteredAndWritesTheStore() throws Exception {
        IPreferenceNode node = PlatformUI.getWorkbench().getPreferenceManager().find(JavaAsyncPreferencePage.ID);
        assertNotNull("the page is not registered", node);
        Preferences.set(Preferences.SERVER_VMARGS, "-Xmx1g");
        TestSupport.ui(() -> {
            Shell shell = new Shell(PlatformUI.getWorkbench().getDisplay());
            try {
                node.createPage();
                node.getPage().createControl(shell);
                assertNotNull(node.getPage().getControl());
                JavaAsyncPreferencePage page = (JavaAsyncPreferencePage) node.getPage();
                Text field = find(page.getControl(), "-Xmx1g");
                assertNotNull("the field of the VM arguments", field);
                field.setText("-Xmx2g");
                assertTrue(page.performOk());
                return null;
            } finally {
                node.disposeResources();
                shell.dispose();
            }
        });
        assertEquals("-Xmx2g", Preferences.getString(Preferences.SERVER_VMARGS));
    }

    private static Text find(Control control, String value) {
        if (control instanceof Text text && text.getText().equals(value)) {
            return text;
        }
        if (control instanceof Composite composite) {
            for (Control child : composite.getChildren()) {
                Text found = find(child, value);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
