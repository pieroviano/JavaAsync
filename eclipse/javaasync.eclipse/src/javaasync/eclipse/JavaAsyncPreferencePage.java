package javaasync.eclipse;

import org.eclipse.jface.preference.BooleanFieldEditor;
import org.eclipse.jface.preference.ComboFieldEditor;
import org.eclipse.jface.preference.DirectoryFieldEditor;
import org.eclipse.jface.preference.FieldEditorPreferencePage;
import org.eclipse.jface.preference.IntegerFieldEditor;
import org.eclipse.jface.preference.StringFieldEditor;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;
import org.eclipse.ui.preferences.ScopedPreferenceStore;

/** Window > Preferences > JavaAsync: the options of the VS Code extension. */
public class JavaAsyncPreferencePage extends FieldEditorPreferencePage implements IWorkbenchPreferencePage {

    public static final String ID = "javaasync.eclipse.preferences";

    public JavaAsyncPreferencePage() {
        super(GRID);
        setPreferenceStore(new ScopedPreferenceStore(InstanceScope.INSTANCE, Preferences.NODE));
        setDescription("The language server settings apply when the server starts: use \"Restart Language Server\" "
                + "(Quick Access, Ctrl+3) after a change.");
    }

    @Override
    public void init(IWorkbench workbench) {
        // Nothing to do.
    }

    @Override
    protected void createFieldEditors() {
        DirectoryFieldEditor jdk = new DirectoryFieldEditor(Preferences.JDK_HOME, "JDK home (Java 25 or later):",
                getFieldEditorParent());
        jdk.setEmptyStringAllowed(true);
        addField(jdk);
        addField(new StringFieldEditor(Preferences.SERVER_VMARGS, "Server VM arguments (for example -Xmx1g):",
                getFieldEditorParent()));
        IntegerFieldEditor debounce = new IntegerFieldEditor(Preferences.SERVER_DEBOUNCE,
                "Analysis delay after typing (ms):", getFieldEditorParent());
        debounce.setValidRange(0, 60000);
        addField(debounce);
        addField(new BooleanFieldEditor(Preferences.GENERATE_ON_SAVE, "Generate Java when a .jasync file is saved",
                getFieldEditorParent()));
        addField(new BooleanFieldEditor(Preferences.INJECT_BEFORE_LAUNCH,
                "Write the debugging line map (SMAP) before a launch", getFieldEditorParent()));
        addField(new ComboFieldEditor(Preferences.OPEN_SOURCE_WHEN_STOPPED,
                "Open the .jasync source when stopped in generated Java:",
                new String[][] { { "Automatically", "auto" }, { "Ask first", "ask" }, { "Never", "never" } },
                getFieldEditorParent()));
        addField(new BooleanFieldEditor(Preferences.ADD_TO_SOURCE_PATHS,
                "Add the generated folders to the source paths", getFieldEditorParent()));
        addField(new BooleanFieldEditor(Preferences.REDIRECT_GENERATED,
                "Open the .jasync source instead of a generated Java file", getFieldEditorParent()));
        addField(new BooleanFieldEditor(Preferences.VERSION_CHECK,
                "Warn when the build plugin version differs from the bundled compiler", getFieldEditorParent()));
        addField(new ComboFieldEditor(Preferences.TRACE_SERVER, "Trace the server messages in the console:",
                new String[][] { { "Off", "off" }, { "Messages", "messages" }, { "Verbose", "verbose" } },
                getFieldEditorParent()));
    }
}
