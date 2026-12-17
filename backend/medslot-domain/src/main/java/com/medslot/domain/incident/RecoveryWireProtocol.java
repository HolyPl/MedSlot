package com.medslot.domain.incident;

import com.medslot.domain.incident.RecoveryModel.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

/**
 * Deterministic length-prefixed binary wire protocol for D-M07-02 multi-appointment CP-SAT recovery
 * between parent JVM and isolated Linux Docker child JVM (magic 0x4D535232 "MSR2", <= 8 MiB frame limit).
 * Carries only local IDs and integer microseconds (zero patient PII).
 */
public final class RecoveryWireProtocol {
    public static final int MAGIC = 0x4D535232; // "MSR2"
    public static final int VERSION = 2;
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    private RecoveryWireProtocol() {}

    public record RecoveryWireRequest(
        String requestId,
        RecoveryProblem problem,
        int topK,
        long timeoutMillis
    ) {}

    public record RecoveryWireResponse(
        String requestId,
        long workerPid,
        RecoverySolveResult result
    ) {}

    public static byte[] encodeRequest(RecoveryWireRequest req) throws IOException {
        var baos = new ByteArrayOutputStream();
        var out = new DataOutputStream(baos);
        out.writeInt(VERSION);
        writeStr(out, req.requestId());
        out.writeInt(req.topK());
        out.writeLong(req.timeoutMillis());

        RecoveryProblem p = req.problem();
        writeStr(out, p.domainId());
        out.writeLong(p.t0Us());
        out.writeInt(p.maxTotalCandidates());
        out.writeInt(p.maxCliqueMembers());

        out.writeInt(p.totalBucketCapacityByKey().size());
        for (var e : p.totalBucketCapacityByKey().entrySet()) {
            writeStr(out, e.getKey());
            out.writeLong(e.getValue());
        }

        out.writeInt(p.appointments().size());
        for (var a : p.appointments()) {
            writeStr(out, a.appointmentId());
            writeStr(out, a.patientId());
            out.writeBoolean(a.damaged());
            out.writeBoolean(a.allowUnresolved());
            out.writeBoolean(a.forceUnresolved());
            out.writeInt(a.targetTaskCountInR());
            writeStr(out, a.unresolvedReason() == null ? "" : a.unresolvedReason());
        }

        out.writeInt(p.edges().size());
        for (var e : p.edges()) {
            writeStr(out, e.fromTaskId());
            writeStr(out, e.toTaskId());
            out.writeLong(e.minGapUs());
        }

        out.writeInt(p.tasks().size());
        for (var t : p.tasks()) {
            writeStr(out, t.taskId());
            writeStr(out, t.appointmentId());
            writeStr(out, t.patientId());
            out.writeBoolean(t.inOriginalTargetR());
            out.writeBoolean(t.frozen());
            out.writeBoolean(t.directlyDamaged());
            out.writeLong(t.originalStartUs());
            out.writeLong(t.originalDurationUs());
            out.writeLong(t.originalLocalDay().toEpochDay());
            out.writeInt(t.options().size());
            for (var o : t.options()) {
                writeStr(out, o.choiceId());
                out.writeBoolean(o.originalSentinel());
                out.writeLong(o.startUs());
                out.writeLong(o.durationUs());
                out.writeLong(o.localServiceDay().toEpochDay());
                out.writeLong(o.patientSpan().startUs());
                out.writeLong(o.patientSpan().endUs());
                out.writeLong(o.absTimeShiftUs());
                out.writeInt(o.changedResourceSlots());
                out.writeInt(o.softPenalty());
                out.writeBoolean(o.changedFromOriginal());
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

    public static RecoveryWireRequest decodeRequest(byte[] payload) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        int ver = in.readInt();
        if (ver != VERSION) throw new IOException("Unsupported recovery wire version: " + ver);
        String reqId = readStr(in);
        int topK = in.readInt();
        long timeoutMs = in.readLong();

        String domainId = readStr(in);
        long t0Us = in.readLong();
        int maxCand = in.readInt();
        int maxCliq = in.readInt();

        int bCnt = in.readInt();
        var buckets = new LinkedHashMap<String, Long>(bCnt);
        for (int i = 0; i < bCnt; i++) buckets.put(readStr(in), in.readLong());

        int aCnt = in.readInt();
        var appts = new ArrayList<RecoveryAppointment>(aCnt);
        for (int i = 0; i < aCnt; i++) {
            appts.add(new RecoveryAppointment(readStr(in), readStr(in), in.readBoolean(),
                in.readBoolean(), in.readBoolean(), in.readInt(), readStr(in)));
        }

        int eCnt = in.readInt();
        var edges = new ArrayList<RecoveryDagEdge>(eCnt);
        for (int i = 0; i < eCnt; i++) edges.add(new RecoveryDagEdge(readStr(in), readStr(in), in.readLong()));

        int tCnt = in.readInt();
        var tasks = new ArrayList<RecoveryTask>(tCnt);
        for (int i = 0; i < tCnt; i++) {
            String tid = readStr(in), aid = readStr(in), pid = readStr(in);
            boolean inR = in.readBoolean(), frz = in.readBoolean(), dmg = in.readBoolean();
            long oStart = in.readLong(), oDur = in.readLong();
            LocalDate oDay = LocalDate.ofEpochDay(in.readLong());
            int oCnt = in.readInt();
            var opts = new ArrayList<RecoveryOption>(oCnt);
            for (int j = 0; j < oCnt; j++) {
                String cid = readStr(in);
                boolean sent = in.readBoolean();
                long sUs = in.readLong(), dUs = in.readLong();
                LocalDate lDay = LocalDate.ofEpochDay(in.readLong());
                var pSpan = new SpanUs(in.readLong(), in.readLong());
                long shift = in.readLong();
                int chgSlots = in.readInt(), sPen = in.readInt();
                boolean chg = in.readBoolean();
                int uCnt = in.readInt();
                var uSpans = new LinkedHashMap<String, SpanUs>(uCnt);
                for (int u = 0; u < uCnt; u++) uSpans.put(readStr(in), new SpanUs(in.readLong(), in.readLong()));
                int qCnt = in.readInt();
                var qDem = new LinkedHashMap<String, Long>(qCnt);
                for (int q = 0; q < qCnt; q++) qDem.put(readStr(in), in.readLong());
                opts.add(new RecoveryOption(cid, sent, sUs, dUs, lDay, pSpan, uSpans, qDem, shift, chgSlots, sPen, chg));
            }
            tasks.add(new RecoveryTask(tid, aid, pid, inR, frz, dmg, oStart, oDur, oDay, opts));
        }
        return new RecoveryWireRequest(reqId, new RecoveryProblem(domainId, t0Us, appts, tasks, edges, buckets, maxCand, maxCliq), topK, timeoutMs);
    }

    public static byte[] encodeResponse(RecoveryWireResponse resp) throws IOException {
        var baos = new ByteArrayOutputStream();
        var out = new DataOutputStream(baos);
        out.writeInt(VERSION);
        writeStr(out, resp.requestId());
        out.writeLong(resp.workerPid());
        RecoverySolveResult r = resp.result();
        writeStr(out, r.domainId());
        writeStr(out, r.status().name());
        out.writeBoolean(r.domainExhausted());
        out.writeInt(r.layersOptimal());
        out.writeLong(r.elapsedNanos());
        writeStr(out, r.reason() == null ? "" : r.reason());
        out.writeInt(r.cliqueCount());
        out.writeInt(r.totalCliqueMembers());
        out.writeInt(r.solutions().size());
        for (var s : r.solutions()) {
            writeStr(out, s.changeSignature());
            out.writeInt(s.chosenChoiceIdByTask().size());
            for (var e : s.chosenChoiceIdByTask().entrySet()) {
                writeStr(out, e.getKey());
                writeStr(out, e.getValue());
            }
            out.writeInt(s.unresolvedAppointmentIds().size());
            for (String ua : s.unresolvedAppointmentIds()) writeStr(out, ua);
            RecoveryObjective obj = s.objective();
            out.writeInt(obj.unresolvedAppointments());
            out.writeInt(obj.unresolvedTargetTasks());
            out.writeInt(obj.changedPatients());
            out.writeLong(obj.totalAbsTimeShiftUs());
            out.writeInt(obj.changedResourceSlots());
            out.writeLong(obj.sameDayWaitingUs());
            out.writeLong(obj.totalSoftPenalty());
        }
        out.flush();
        return baos.toByteArray();
    }

    public static RecoveryWireResponse decodeResponse(byte[] payload) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        int ver = in.readInt();
        if (ver != VERSION) throw new IOException("Unsupported recovery wire version: " + ver);
        String reqId = readStr(in);
        long pid = in.readLong();
        String domainId = readStr(in);
        RecoveryStatus st = RecoveryStatus.valueOf(readStr(in));
        boolean exhausted = in.readBoolean();
        int layersOpt = in.readInt();
        long elapsed = in.readLong();
        String reason = readStr(in);
        int cliqCnt = in.readInt();
        int cliqMem = in.readInt();
        int sCnt = in.readInt();
        var sols = new ArrayList<RecoverySolution>(sCnt);
        for (int i = 0; i < sCnt; i++) {
            String sig = readStr(in);
            int mCnt = in.readInt();
            var map = new LinkedHashMap<String, String>(mCnt);
            for (int j = 0; j < mCnt; j++) map.put(readStr(in), readStr(in));
            int uCnt = in.readInt();
            var unres = new LinkedHashSet<String>(uCnt);
            for (int j = 0; j < uCnt; j++) unres.add(readStr(in));
            var obj = new RecoveryObjective(in.readInt(), in.readInt(), in.readInt(),
                in.readLong(), in.readInt(), in.readLong(), in.readLong());
            sols.add(new RecoverySolution(map, unres, obj, sig));
        }
        return new RecoveryWireResponse(reqId, pid,
            new RecoverySolveResult(domainId, st, exhausted, layersOpt, elapsed, reason, sols, cliqCnt, cliqMem));
    }

    public static void writeFrame(OutputStream os, byte[] payload) throws IOException {
        if (payload.length > MAX_FRAME_BYTES) throw new IOException("Frame exceeds 8 MiB: " + payload.length);
        var dos = new DataOutputStream(os);
        dos.writeInt(MAGIC);
        dos.writeInt(payload.length);
        dos.write(payload);
        dos.flush();
    }

    public static byte[] readFrame(InputStream is) throws IOException {
        var dis = new DataInputStream(is);
        int magic = dis.readInt();
        if (magic != MAGIC) throw new IOException("Bad recovery frame magic: 0x" + Integer.toHexString(magic));
        int len = dis.readInt();
        if (len < 0 || len > MAX_FRAME_BYTES) throw new IOException("Invalid recovery frame length: " + len);
        byte[] buf = new byte[len];
        dis.readFully(buf);
        return buf;
    }

    private static void writeStr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readStr(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > MAX_FRAME_BYTES) throw new IOException("Invalid string length: " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
