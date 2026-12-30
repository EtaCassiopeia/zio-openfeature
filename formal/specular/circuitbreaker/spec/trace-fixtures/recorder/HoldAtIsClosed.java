import com.sun.jdi.*;
import com.sun.jdi.connect.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.*;
import java.util.Map;

/**
 * Runs a main class under the Java debugger interface and holds the delegate's emitter thread for a second at the entry of
 * CircuitBreaker.isClosed: between reset() and isClosed in onDelegateEvent (CircuitBreakerProvider.scala:209), where no
 * seam of the test side reaches.  Every other thread runs on.  The classes are the unmodified ones.
 *
 *   java HoldAtIsClosed.java <class path> <main class and its arguments>
 */
public class HoldAtIsClosed {
    public static void main(String[] args) throws Exception {
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> with = connector.defaultArguments();
        with.get("options").setValue("-cp \"" + args[0] + "\"");
        with.get("main").setValue(args[1]);
        VirtualMachine vm = connector.launch(with);
        vm.process().getErrorStream().close();
        Thread out = new Thread(() -> { try { vm.process().getInputStream().transferTo(System.out); } catch (Exception e) { } });
        out.start();
        ClassPrepareRequest prepared = vm.eventRequestManager().createClassPrepareRequest();
        prepared.addClassFilter("zio.openfeature.extras.CircuitBreaker");
        prepared.enable();
        while (true) {
            EventSet events;
            try { events = vm.eventQueue().remove(); } catch (VMDisconnectedException e) { break; }
            boolean held = false;
            for (Event event : events) {
                if (event instanceof ClassPrepareEvent p) {
                    Location entry = p.referenceType().methodsByName("isClosed").get(0).location();
                    BreakpointRequest stop = vm.eventRequestManager().createBreakpointRequest(entry);
                    stop.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                    stop.enable();
                } else if (event instanceof BreakpointEvent b && b.thread().name().startsWith("openfeature-event-emitter")) {
                    held = true;
                    System.out.println("held " + b.thread().name() + " at " + b.location());
                    new Thread(() -> {
                        try { Thread.sleep(1000); events.resume(); } catch (Exception e) { }
                    }).start();
                }
            }
            if (!held) events.resume();
        }
        out.join();
    }
}
