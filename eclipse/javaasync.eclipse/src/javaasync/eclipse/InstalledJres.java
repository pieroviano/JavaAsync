package javaasync.eclipse;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.jdt.launching.IVMInstall;
import org.eclipse.jdt.launching.IVMInstallType;
import org.eclipse.jdt.launching.JavaRuntime;

/** The runtimes that are installed in Eclipse (Window > Preferences > Java > Installed JREs), the default first. */
final class InstalledJres {

    private InstalledJres() {
    }

    static List<JdkLocator.Candidate> candidates() {
        List<JdkLocator.Candidate> result = new ArrayList<>();
        try {
            IVMInstall defaultVm = JavaRuntime.getDefaultVMInstall();
            if (defaultVm != null && defaultVm.getInstallLocation() != null) {
                result.add(candidate(defaultVm));
            }
            for (IVMInstallType type : JavaRuntime.getVMInstallTypes()) {
                for (IVMInstall vm : type.getVMInstalls()) {
                    if (vm.getInstallLocation() != null) {
                        result.add(candidate(vm));
                    }
                }
            }
        } catch (RuntimeException e) {
            JavaAsyncConsole.log("Could not list the installed JREs: " + e);
        }
        return result;
    }

    private static JdkLocator.Candidate candidate(IVMInstall vm) {
        return new JdkLocator.Candidate("the installed JRE " + vm.getName(), vm.getInstallLocation().getPath());
    }
}
