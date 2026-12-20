package javaasync.eclipse.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.jdt.junit.JUnitCore;
import org.eclipse.jdt.junit.TestRunListener;
import org.eclipse.jdt.junit.model.ITestCaseElement;
import org.eclipse.jdt.junit.model.ITestElement;
import org.eclipse.jdt.junit.model.ITestRunSession;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

/** Runs a test class with the JUnit launcher of JDT, as Run As > JUnit Test does, and collects what the JUnit view would show. */
final class JunitSupport {

    private static final String LAUNCH_TYPE = "org.eclipse.jdt.junit.launchconfig";
    private static final String ATTR_TEST_RUNNER_KIND = "org.eclipse.jdt.junit.TEST_KIND";
    private static final String ATTR_NO_DISPLAY = "org.eclipse.jdt.junit.NO_DISPLAY";
    static final String JUNIT5 = "org.eclipse.jdt.junit.loader.junit5";
    static final String JUNIT6 = "org.eclipse.jdt.junit.loader.junit6";

    private JunitSupport() {
    }

    /** The outcome of one test method. */
    record Case(String className, String method, ITestElement.Result result, String trace) {

        boolean passed() {
            return result == ITestElement.Result.OK;
        }

        /** The line (1-based) of the frame of the class in the failure trace, as the JUnit view shows it, or -1. */
        int lineOfFrame(String simpleFile) {
            Matcher matcher = Pattern.compile("\\(" + Pattern.quote(simpleFile) + ":(\\d+)\\)").matcher(trace == null ? "" : trace);
            return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
        }
    }

    /** What a session reported. */
    record Run(boolean finished, List<Case> cases, String output) {

        Case find(String method) {
            return cases.stream().filter(c -> c.method().equals(method)).findFirst().orElse(null);
        }
    }

    /** Launches {@code type} of the project with the test kind and waits for the session to end. */
    static Run run(String project, String type, String kind, int seconds) throws Exception {
        List<Case> cases = new ArrayList<>();
        CompletableFuture<Boolean> finished = new CompletableFuture<>();
        TestRunListener listener = new TestRunListener() {
            @Override
            public void testCaseFinished(ITestCaseElement element) {
                ITestElement.FailureTrace trace = element.getFailureTrace();
                synchronized (cases) {
                    cases.add(new Case(element.getTestClassName(), element.getTestMethodName(), element.getTestResult(false),
                            trace == null ? null : trace.getTrace()));
                }
            }

            @Override
            public void sessionFinished(ITestRunSession session) {
                finished.complete(true);
            }
        };
        JUnitCore.addTestRunListener(listener);
        ILaunch launch = null;
        try {
            ILaunchConfigurationType configurationType = DebugPlugin.getDefault().getLaunchManager().getLaunchConfigurationType(LAUNCH_TYPE);
            ILaunchConfigurationWorkingCopy copy = configurationType.newInstance(null, "javaasync-junit-" + project);
            copy.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, project);
            copy.setAttribute(IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, type);
            copy.setAttribute(ATTR_TEST_RUNNER_KIND, kind);
            copy.setAttribute(ATTR_NO_DISPLAY, true);
            launch = copy.doSave().launch(ILaunchManager.RUN_MODE, new NullProgressMonitor());
            boolean done;
            try {
                done = finished.get(seconds, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                done = false;
            }
            synchronized (cases) {
                return new Run(done, List.copyOf(cases), output(launch));
            }
        } finally {
            JUnitCore.removeTestRunListener(listener);
            if (launch != null) {
                if (!launch.isTerminated()) {
                    launch.terminate();
                }
                DebugPlugin.getDefault().getLaunchManager().removeLaunch(launch);
            }
        }
    }

    /** What the launched JVM wrote to its output and error streams, for the message of a failed assertion. */
    private static String output(ILaunch launch) {
        StringBuilder text = new StringBuilder("launch terminated=" + launch.isTerminated() + " config=" + launch.getLaunchConfiguration().getName() + "\n");
        for (var process : launch.getProcesses()) {
            try {
                text.append("exit=").append(process.isTerminated() ? process.getExitValue() : "running").append(" label=").append(process.getLabel()).append("\n");
            } catch (Exception e) {
                text.append(e);
            }
            if (process.getStreamsProxy() != null) {
                text.append(process.getStreamsProxy().getOutputStreamMonitor().getContents())
                        .append(process.getStreamsProxy().getErrorStreamMonitor().getContents());
            }
        }
        return text.toString();
    }
}
