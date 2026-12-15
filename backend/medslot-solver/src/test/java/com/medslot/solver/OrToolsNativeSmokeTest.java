package com.medslot.solver;

import com.google.ortools.Loader;
import com.google.ortools.sat.CpModel;
import com.google.ortools.sat.CpSolver;
import com.google.ortools.sat.CpSolverStatus;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Real JNI smoke only. No medical resources, snapshots, quotas or booking side effects. */
@Timeout(30)
class OrToolsNativeSmokeTest {
    @BeforeAll static void loadNative() throws Exception {
        var properties = new Properties();
        try (var source = Loader.class.getResourceAsStream("/META-INF/maven/com.google.ortools/ortools-java/pom.properties")) {
            assertNotNull(source, "OR-Tools Maven identity missing");
            properties.load(source);
        }
        assertEquals("9.15.6755", properties.getProperty("version"));
        System.out.printf("ORTOOLS_SMOKE artifact=%s java=%s os=%s arch=%s%n",
                properties.getProperty("version"),System.getProperty("java.version"),
                System.getProperty("os.name"),System.getProperty("os.arch"));
        Loader.loadNativeLibraries(); // A failure must fail the suite, never skip or fall back to a mock.
    }
    private CpSolver solver() {
        var solver = new CpSolver();
        solver.getParameters().setMaxTimeInSeconds(5).setNumSearchWorkers(1).setRandomSeed(30306);
        return solver;
    }
    @Test void nativeSolverFindsAndIndependentlyChecksFixedIntegerWitness() {
        var model = new CpModel();
        var x = model.newIntVar(0, 10, "x");
        model.addEquality(x, 7);
        var solver = solver();
        var status = solver.solve(model);
        assertTrue(status == CpSolverStatus.FEASIBLE || status == CpSolverStatus.OPTIMAL, status::name);
        long value = solver.value(x);
        assertEquals(7, value); // Hand-derived witness; not merely trusting the status string.
        assertTrue(value >= 0 && value <= 10);
        System.out.printf("ORTOOLS_FEASIBLE status=%s x=%d%n",status,value);
    }
    @Test void contradictoryFiniteModelIsProvenInfeasible() {
        var model = new CpModel();
        var x = model.newIntVar(0, 1, "x");
        model.addEquality(x, 0);
        model.addEquality(x, 1);
        var status = solver().solve(model);
        assertEquals(CpSolverStatus.INFEASIBLE, status);
        System.out.printf("ORTOOLS_INFEASIBLE status=%s%n",status);
    }
    @Test void repeatedNativeLoadAndNewSolverRemainUsable() {
        Loader.loadNativeLibraries();
        Loader.loadNativeLibraries();
        var model = new CpModel();
        var only = model.newIntVar(3, 3, "only");
        var solver = solver();
        var status = solver.solve(model);
        assertTrue(status == CpSolverStatus.FEASIBLE || status == CpSolverStatus.OPTIMAL);
        assertEquals(3, solver.value(only));
    }
}
