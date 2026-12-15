package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

/**
 * Deterministic, zero-dependency length-prefixed binary wire protocol between parent JVM
 * ({@code CpSatSubprocessClient}) and isolated child JVM ({@code CpSatSubprocessWorker}) (D-M03-05 §5, D-M03-06 §4).
 *
 * <p>Frame format: [4-byte magic 0x4D535331 "MSS1"][4-byte payload length <= 8 MiB][payload bytes].
 * Child worker receives only local task/choice IDs and integer microseconds (zero tenant/patient PII).
 */
public final class CpSatWireProtocol {
    public static final int MAGIC = 0x4D535331; // "MSS1"
    public static final int VERSION = 1;
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    private CpSatWireProtocol() {}

    public record WireRequest(
        String requestId,
        OrderProblem problem,
        int topK,
        long timeoutMillis
    ) {}

    public record WireSolution(
        Map<String, String> chosenChoiceIdByTask,
        LexObjective objective
    ) {}

    public record WireResponse(
        String requestId,
        String domainId,
        long workerPid,
        SolveStatus status,
        boolean domainExhausted,
        long nodesExplored,
        long elapsedNanos,
        String reason,
        List<WireSolution> solutions
    ) {}

    public static byte[] encodeRequest(WireRequest req) throws IOException {
        var baos = new ByteArrayOutputStream();
        var out = new DataOutputStream(baos);
        out.writeInt(VERSION);
        writeStr(out, req.requestId());
        out.writeInt(req.topK());
        out.writeLong(req.timeoutMillis());

        OrderProblem p = req.problem();
        writeStr(out, p.domainId());
        out.writeBoolean(p.strictSameDay());
        out.writeLong(p.hardWindowStartUs());
        out.writeLong(p.hardWindowEndUs());

        out.writeInt(p.quantityBalances().size());
        for (var e : p.quantityBalances().entrySet()) {
            writeStr(out, e.getKey());
            out.writeLong(e.getValue());
        }

        out.writeInt(p.edges().size());
        for (DagEdge e : p.edges()) {
            writeStr(out, e.fromTaskId());
            writeStr(out, e.toTaskId());
            out.writeLong(e.minGapUs());
        }

        out.writeInt(p.tasks().size());
        for (TaskSpec t : p.tasks()) {
            writeStr(out, t.taskId());
            out.writeInt(t.options().size());
            for (CandidateOption o : t.options()) {
                writeStr(out, o.choiceId());
                out.writeLong(o.startUs());
                out.writeLong(o.durationUs());
                out.writeLong(o.serviceStartDay().toEpochDay());
                out.writeLong(o.serviceEndDay().toEpochDay());
                out.writeLong(o.patientSpan().startUs());
                out.writeLong(o.patientSpan().endUs());
                out.writeInt(o.softPenalty());
                out.writeInt(o.unitSpans().size());
                for (var ue : o.unitSpans().entrySet()) {
                    writeStr(out, ue.getKey());
                    out.writeLong(ue.getValue().startUs());
                    out.writeLong(ue.getValue().endUs());
                }
                out.writeInt(o.quantityDemands().size());
                for (var qe : o.quantityDemands().entrySet()) {
                    writeStr(out, qe.getKey());
                    out.writeLong(qe.getValue());
                }
            }
        }
        out.flush();
        return baos.toByteArray();
    }

    public static WireRequest decodeRequest(byte[] payload) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        int ver = in.readInt();
        if (ver != VERSION) throw new IOException("unsupported wire version: " + ver);
        String reqId = readStr(in);
        int topK = in.readInt();
        long timeoutMs = in.readLong();

        String domainId = readStr(in);
        boolean strictSameDay = in.readBoolean();
        long hwStart = in.readLong();
        long hwEnd = in.readLong();

        int balCount = in.readInt();
        var balances = new LinkedHashMap<String, Long>(balCount * 2);
        for (int i = 0; i < balCount; i++) {
            balances.put(readStr(in), in.readLong());
        }

        int edgeCount = in.readInt();
        var edges = new ArrayList<DagEdge>(edgeCount);
        for (int i = 0; i < edgeCount; i++) {
            edges.add(new DagEdge(readStr(in), readStr(in), in.readLong()));
        }

        int taskCount = in.readInt();
        var tasks = new ArrayList<TaskSpec>(taskCount);
        for (int i = 0; i < taskCount; i++) {
            String tid = readStr(in);
            int optCount = in.readInt();
            var opts = new ArrayList<CandidateOption>(optCount);
            for (int j = 0; j < optCount; j++) {
                String cid = readStr(in);
                long startUs = in.readLong();
                long durUs = in.readLong();
                LocalDate sDay = LocalDate.ofEpochDay(in.readLong());
                LocalDate eDay = LocalDate.ofEpochDay(in.readLong());
                var pSpan = new IntervalMicros(in.readLong(), in.readLong());
                int soft = in.readInt();
                int uCount = in.readInt();
                var uSpans = new LinkedHashMap<String, IntervalMicros>(uCount * 2);
                for (int u = 0; u < uCount; u++) {
                    uSpans.put(readStr(in), new IntervalMicros(in.readLong(), in.readLong()));
                }
                int qCount = in.readInt();
                var qDem = new LinkedHashMap<String, Long>(qCount * 2);
                for (int q = 0; q < qCount; q++) {
                    qDem.put(readStr(in), in.readLong());
                }
                opts.add(new CandidateOption(cid, tid, startUs, durUs, sDay, eDay, pSpan, uSpans, qDem, soft));
            }
            tasks.add(new TaskSpec(tid, opts));
        }
        return new WireRequest(reqId, new OrderProblem(domainId, tasks, edges, balances, strictSameDay, hwStart, hwEnd), topK, timeoutMs);
    }

    public static byte[] encodeResponse(WireResponse resp) throws IOException {
        var baos = new ByteArrayOutputStream();
        var out = new DataOutputStream(baos);
        out.writeInt(VERSION);
        writeStr(out, resp.requestId());
        writeStr(out, resp.domainId());
        out.writeLong(resp.workerPid());
        writeStr(out, resp.status().name());
        out.writeBoolean(resp.domainExhausted());
        out.writeLong(resp.nodesExplored());
        out.writeLong(resp.elapsedNanos());
        writeStr(out, resp.reason() == null ? "" : resp.reason());
        out.writeInt(resp.solutions().size());
        for (WireSolution sol : resp.solutions()) {
            out.writeInt(sol.chosenChoiceIdByTask().size());
            for (var e : sol.chosenChoiceIdByTask().entrySet()) {
                writeStr(out, e.getKey());
                writeStr(out, e.getValue());
            }
            LexObjective o = sol.objective();
            out.writeInt(o.distinctDays());
            out.writeInt(o.softPenalty());
            out.writeLong(o.sameDayIdleUs());
            out.writeLong(o.makespanUs());
        }
        out.flush();
        return baos.toByteArray();
    }

    public static WireResponse decodeResponse(byte[] payload) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        int ver = in.readInt();
        if (ver != VERSION) throw new IOException("unsupported wire version: " + ver);
        String reqId = readStr(in);
        String domainId = readStr(in);
        long pid = in.readLong();
        SolveStatus status = SolveStatus.valueOf(readStr(in));
        boolean exhausted = in.readBoolean();
        long nodes = in.readLong();
        long elapsed = in.readLong();
        String reason = readStr(in);
        int solCount = in.readInt();
        var sols = new ArrayList<WireSolution>(solCount);
        for (int i = 0; i < solCount; i++) {
            int tCount = in.readInt();
            var map = new LinkedHashMap<String, String>(tCount * 2);
            for (int j = 0; j < tCount; j++) {
                map.put(readStr(in), readStr(in));
            }
            var obj = new LexObjective(in.readInt(), in.readInt(), in.readLong(), in.readLong());
            sols.add(new WireSolution(map, obj));
        }
        return new WireResponse(reqId, domainId, pid, status, exhausted, nodes, elapsed, reason, sols);
    }

    public static void writeFrame(OutputStream rawOut, byte[] payload) throws IOException {
        if (payload.length > MAX_FRAME_BYTES) throw new IOException("frame exceeds max bytes: " + payload.length);
        var out = new DataOutputStream(rawOut);
        out.writeInt(MAGIC);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    public static byte[] readFrame(InputStream rawIn) throws IOException {
        var in = new DataInputStream(rawIn);
        int magic = in.readInt();
        if (magic != MAGIC) throw new IOException("invalid frame magic: 0x" + Integer.toHexString(magic));
        int len = in.readInt();
        if (len < 0 || len > MAX_FRAME_BYTES) throw new IOException("invalid frame length: " + len);
        byte[] buf = new byte[len];
        in.readFully(buf);
        return buf;
    }

    private static void writeStr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readStr(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1_048_576) throw new IOException("invalid string length: " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
