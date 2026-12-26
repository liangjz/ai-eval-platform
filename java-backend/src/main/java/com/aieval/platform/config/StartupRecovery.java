package com.aieval.platform.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.aieval.platform.engine.RagDatasetGenerator;
import com.aieval.platform.engine.ScenarioSnapshot;
import com.aieval.platform.persistence.DatabaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Startup recovery ported from {@code backend/app/main.py:70-106}.
 *
 * <p>Recovers stale RAG jobs and backfills frozen scenario snapshots for
 * historical evaluation tasks created before snapshotting existed.</p>
 */
@Component
public class StartupRecovery implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(StartupRecovery.class);

    private final DatabaseService db;
    private final RagDatasetGenerator ragDatasetGenerator;

    public StartupRecovery(DatabaseService db, RagDatasetGenerator ragDatasetGenerator) {
        this.db = db;
        this.ragDatasetGenerator = ragDatasetGenerator;
    }

    @Override
    public void run(ApplicationArguments args) {
        ragDatasetGenerator.recoverStaleJobs();
        backfillScenarioSnapshots();
    }

    private void backfillScenarioSnapshots() {
        List<Map<String, Object>> tasks = db.query(
                "SELECT id, scenario_id FROM eval_tasks WHERE scenario_snapshot IS NULL");
        if (tasks.isEmpty()) {
            return;
        }
        int recovered = 0;
        for (Map<String, Object> task : tasks) {
            Map<String, Object> scenario = db.queryOne(
                    "SELECT * FROM eval_scenarios WHERE id = ?", task.get("scenario_id"));
            if (scenario == null) {
                continue;
            }
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("scenario_snapshot", ScenarioSnapshot.build(scenario, List.of(), db));
            db.update("eval_tasks", values, "id = ?", task.get("id"));
            recovered++;
        }
        LOGGER.info("Backfilled scenario snapshots for {} of {} historical evaluation tasks",
                recovered, tasks.size());
    }
}
