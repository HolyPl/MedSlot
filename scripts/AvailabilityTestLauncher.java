import java.io.PrintWriter;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Runs real JUnit discovery without editing A's shared Maven reactor. */
public class AvailabilityTestLauncher {
    public static void main(String[] args) {
        var listener = new SummaryGeneratingListener();
        var request = LauncherDiscoveryRequestBuilder.request().selectors(
                DiscoverySelectors.selectClass("com.medslot.domain.availability.ExactAvailabilityTest")).build();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        summary.printTo(new PrintWriter(System.out, true));
        summary.printFailuresTo(new PrintWriter(System.out, true));
        if (summary.getTestsFoundCount() != 11 || summary.getTestsSucceededCount() != 11
                || summary.getTotalFailureCount() != 0) throw new AssertionError("JUnit suite incomplete or failed");
    }
}
