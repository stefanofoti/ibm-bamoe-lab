package signal.reproducer;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.kie.kogito.Application;
import org.kie.kogito.Model;
import org.kie.kogito.process.Process;
import org.kie.kogito.process.ProcessService;
import org.kie.kogito.services.uow.UnitOfWorkExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import signal.reproducer.QueryMonitor.QueryStats;

/**
 * Endpoints.
 * <ul>
 * <li>POST /signal-reproducer/seed: starts N SignalWaitProcess instances that stop on the signal catch.</li>
 * <li>POST /signal-reproducer/signal/{id}: sends the signal to one instance with
 * ProcessService.signalProcessInstance, and reports every database query it ran (rows, bytes, time).</li>
 * <li>GET /signal-reproducer/waiting: table sizes, payload of the waiting instances, sample ids.</li>
 * </ul>
 */
@RestController
@RequestMapping("/signal-reproducer")
@SuppressWarnings({ "unchecked", "rawtypes" })
public class SignalReproducerController {

    private static final Logger LOG = LoggerFactory.getLogger(SignalReproducerController.class);
    private static final String PROCESS_ID = "SignalWaitProcess";
    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private final Process process;
    private final ProcessService processService;
    private final Application application;
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public SignalReproducerController(List<Process<?>> processes, ProcessService processService,
            Application application, DataSource dataSource) {
        this.process = processes.stream().filter(p -> PROCESS_ID.equals(p.id())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Process " + PROCESS_ID + " not found"));
        this.processService = processService;
        this.application = application;
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @PostMapping("/seed")
    public Map<String, Object> seed(@RequestParam(defaultValue = "1000") int count,
            @RequestParam(defaultValue = "2048") int fillerBytes,
            @RequestParam(defaultValue = "16") int threads,
            @RequestParam(defaultValue = "A") String category) throws Exception {
        long t0 = System.currentTimeMillis();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            futures.add(pool.submit(() -> UnitOfWorkExecutor.executeInUnitOfWork(application.unitOfWorkManager(), () -> {
                Model model = (Model) process.createModel();
                model.fromMap(Map.of("category", category, "filler", randomString(fillerBytes)));
                process.createInstance(model).start();
                return null;
            })));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
        return Map.of("created", count, "fillerBytes", fillerBytes, "elapsedMs", System.currentTimeMillis() - t0);
    }

    @PostMapping("/signal/{id}")
    public ResponseEntity<Map<String, Object>> signal(@PathVariable String id,
            @RequestParam(defaultValue = "approval-A") String signal) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("processInstanceId", id);
        String error = null;
        Map<String, Object> data = Map.of("outcome", "OK");
        LOG.info("signal START signalProcessInstance(process={} (version {}), id={}, data={}, signalName={})",
                process.id(), process.version(), id, data, signal);
        long t0 = System.currentTimeMillis();
        QueryMonitor.start();
        try {
            ((Optional<Object>) processService.signalProcessInstance(process, id, data, signal))
                    .orElseThrow(() -> new IllegalStateException("Signal could not be sent to process instance " + id));
        } catch (RuntimeException e) {
            error = e.toString();
        } finally {
            res.put("signalMs", System.currentTimeMillis() - t0);
            List<QueryStats> queries = QueryMonitor.stop();
            res.put("queryCount", queries.size());
            res.put("totalRows", queries.stream().mapToLong(QueryStats::rows).sum());
            res.put("totalBytes", queries.stream().mapToLong(QueryStats::bytes).sum());
            res.put("queries", queries);
        }
        if (error != null) {
            res.put("error", error);
        }
        LOG.info("signal END id={} signalMs={} queries={} totalRows={} totalBytes={}{}", id, res.get("signalMs"),
                res.get("queryCount"), res.get("totalRows"), res.get("totalBytes"),
                error == null ? "" : " error=" + error);
        return error == null ? ResponseEntity.ok(res) : ResponseEntity.internalServerError().body(res);
    }

    @GetMapping("/waiting")
    public Map<String, Object> waiting(@RequestParam(defaultValue = "approval-A") String signal,
            @RequestParam(defaultValue = "5") int limit) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("processInstances", jdbc.queryForObject("SELECT count(*) FROM process_instances", Long.class));
        res.put("waitingForSignal", jdbc.queryForObject(
                "SELECT count(*) FROM event_types WHERE event_type = ?", Long.class, signal));
        res.put("payloadTotal", jdbc.queryForObject(
                "SELECT pg_size_pretty(coalesce(sum(length(p.payload)),0)) FROM event_types e "
                        + "JOIN process_instances p ON p.id = e.process_instance_id "
                        + "WHERE p.process_id = ? AND e.event_type = ?",
                String.class, PROCESS_ID, signal));
        res.put("sampleIds", jdbc.queryForList(
                "SELECT process_instance_id FROM event_types WHERE event_type = ? LIMIT ?", String.class, signal, limit));
        return res;
    }

    private String randomString(int len) {
        char[] c = new char[len];
        for (int i = 0; i < len; i++) {
            c[i] = ALPHABET[random.nextInt(ALPHABET.length)];
        }
        return new String(c);
    }
}
