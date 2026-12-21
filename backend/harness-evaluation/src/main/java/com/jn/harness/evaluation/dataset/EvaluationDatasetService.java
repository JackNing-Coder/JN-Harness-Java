package com.jn.harness.evaluation.dataset;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.model.DatasetStatus;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvaluationLayer;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 评测数据集版本化服务：数据集按租户隔离，创建/更新用例/启停用例均生成新的不可变版本快照，
 * 历史版本随时可按版本号查询，供评测任务固定引用与重跑复现。
 */
public class EvaluationDatasetService {

    private final Clock clock;
    private final Map<String, EvalDataset> datasets = new LinkedHashMap<>();
    private final Map<String, NavigableMap<Integer, DatasetVersion>> versionsByDataset = new LinkedHashMap<>();

    public EvaluationDatasetService() {
        this(Clock.systemUTC());
    }

    public EvaluationDatasetService(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 创建数据集并生成初始版本 v1。 */
    public synchronized EvalDataset createDataset(String tenantId, String name, String description,
                                                  EvaluationLayer layer, String targetAgentId,
                                                  List<EvalCase> cases, String note) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (layer == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少评测层",
                    Map.<String, Object>of("field", "layer"));
        }
        List<EvalCase> normalized = normalizeCases(cases);
        long now = clock.millis();
        String datasetId = "eval-ds-" + UUID.randomUUID();
        EvalDataset dataset = new EvalDataset(datasetId, tenantId, name, description, layer, targetAgentId,
                DatasetStatus.ENABLED, 1, now, now);
        DatasetVersion initial = new DatasetVersion(datasetId, tenantId, 1, layer, targetAgentId,
                normalized, now, note == null || note.isBlank() ? "初始版本" : note);
        datasets.put(datasetId, dataset);
        NavigableMap<Integer, DatasetVersion> versions = new TreeMap<>();
        versions.put(1, initial);
        versionsByDataset.put(datasetId, versions);
        return dataset;
    }

    /** 查询数据集元数据，不存在抛 NOT_FOUND，跨租户抛 FORBIDDEN。 */
    public synchronized EvalDataset getDataset(String tenantId, String datasetId) {
        return findOwned(tenantId, datasetId);
    }

    public synchronized List<EvalDataset> listDatasets(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        return datasets.values().stream()
                .filter(dataset -> dataset.tenantId().equals(tenantId))
                .sorted((a, b) -> {
                    int compared = Long.compare(a.createdAtMillis(), b.createdAtMillis());
                    return compared != 0 ? compared : a.datasetId().compareTo(b.datasetId());
                })
                .toList();
    }

    /** 查询指定版本的不可变用例快照。 */
    public synchronized DatasetVersion getVersion(String tenantId, String datasetId, int version) {
        EvalDataset dataset = findOwned(tenantId, datasetId);
        NavigableMap<Integer, DatasetVersion> versions = versionsByDataset.get(dataset.datasetId());
        DatasetVersion snapshot = versions == null ? null : versions.get(version);
        if (snapshot == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测数据集版本不存在",
                    Map.<String, Object>of("datasetId", datasetId, "version", version));
        }
        return snapshot;
    }

    /** 查询数据集当前最新版本快照。 */
    public synchronized DatasetVersion latestVersion(String tenantId, String datasetId) {
        EvalDataset dataset = findOwned(tenantId, datasetId);
        return getVersion(tenantId, datasetId, dataset.latestVersion());
    }

    /** 列出数据集全部历史版本（按版本号升序）。 */
    public synchronized List<DatasetVersion> listVersions(String tenantId, String datasetId) {
        EvalDataset dataset = findOwned(tenantId, datasetId);
        NavigableMap<Integer, DatasetVersion> versions = versionsByDataset.get(dataset.datasetId());
        if (versions == null) {
            return List.of();
        }
        return List.copyOf(versions.values());
    }

    /** 整体替换用例集合并生成新版本（旧版本不可变保留）。 */
    public synchronized DatasetVersion updateCases(String tenantId, String datasetId,
                                                   List<EvalCase> cases, String note) {
        EvalDataset dataset = findOwned(tenantId, datasetId);
        List<EvalCase> normalized = normalizeCases(cases);
        return appendVersion(dataset, normalized, note == null || note.isBlank() ? "更新用例" : note);
    }

    /** 新增或更新单个用例并生成新版本。 */
    public synchronized DatasetVersion addOrUpdateCase(String tenantId, String datasetId,
                                                      EvalCase evalCase, String note) {
        if (evalCase == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测用例为空",
                    Map.<String, Object>of("field", "case"));
        }
        EvalDataset dataset = findOwned(tenantId, datasetId);
        DatasetVersion latest = currentSnapshot(dataset);
        List<EvalCase> updated = new ArrayList<>(latest.cases());
        boolean replaced = false;
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).caseId().equals(evalCase.caseId())) {
                updated.set(i, evalCase);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            updated.add(evalCase);
        }
        String defaultNote = replaced ? "更新评测用例: " + evalCase.caseId() : "新增评测用例: " + evalCase.caseId();
        return appendVersion(dataset, updated, note == null || note.isBlank() ? defaultNote : note);
    }

    /** 启用或停用单个用例并生成新版本；状态未变化时返回当前版本。 */
    public synchronized DatasetVersion setCaseEnabled(String tenantId, String datasetId, String caseId,
                                                      boolean enabled, String note) {
        if (caseId == null || caseId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测用例缺少用例标识",
                    Map.<String, Object>of("field", "caseId"));
        }
        EvalDataset dataset = findOwned(tenantId, datasetId);
        DatasetVersion latest = currentSnapshot(dataset);
        EvalCase target = latest.findCase(caseId)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "评测用例不存在",
                        Map.<String, Object>of("datasetId", datasetId, "caseId", caseId)));
        if (target.enabled() == enabled) {
            return latest;
        }
        List<EvalCase> updated = latest.cases().stream()
                .map(c -> c.caseId().equals(caseId) ? c.withEnabled(enabled) : c)
                .toList();
        String defaultNote = enabled ? "启用评测用例: " + caseId : "停用评测用例: " + caseId;
        return appendVersion(dataset, updated, note == null || note.isBlank() ? defaultNote : note);
    }

    /** 更新数据集元数据（不生成新版本）。 */
    public synchronized EvalDataset updateMetadata(String tenantId, String datasetId, String name,
                                                   String description, String targetAgentId) {
        EvalDataset dataset = findOwned(tenantId, datasetId);
        String resolvedName = name == null || name.isBlank() ? dataset.name() : name;
        String resolvedDescription = description == null ? dataset.description() : description;
        String resolvedTarget = targetAgentId == null ? dataset.targetAgentId() : targetAgentId;
        EvalDataset updated = dataset.withMetadata(resolvedName, resolvedDescription, resolvedTarget,
                clock.millis());
        datasets.put(datasetId, updated);
        return updated;
    }

    public synchronized EvalDataset enableDataset(String tenantId, String datasetId) {
        return setDatasetStatus(tenantId, datasetId, DatasetStatus.ENABLED);
    }

    public synchronized EvalDataset disableDataset(String tenantId, String datasetId) {
        return setDatasetStatus(tenantId, datasetId, DatasetStatus.DISABLED);
    }

    public synchronized EvalDataset setDatasetStatus(String tenantId, String datasetId, DatasetStatus status) {
        if (status == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集状态为空",
                    Map.<String, Object>of("field", "status"));
        }
        EvalDataset dataset = findOwned(tenantId, datasetId);
        EvalDataset updated = dataset.withStatus(status, clock.millis());
        datasets.put(datasetId, updated);
        return updated;
    }

    public synchronized Optional<EvalDataset> findDataset(String tenantId, String datasetId) {
        if (tenantId == null || tenantId.isBlank() || datasetId == null || datasetId.isBlank()) {
            return Optional.empty();
        }
        EvalDataset dataset = datasets.get(datasetId);
        if (dataset == null || !dataset.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(dataset);
    }

    private DatasetVersion appendVersion(EvalDataset dataset, List<EvalCase> cases, String note) {
        NavigableMap<Integer, DatasetVersion> versions = versionsByDataset.get(dataset.datasetId());
        int nextVersion = dataset.latestVersion() + 1;
        long now = clock.millis();
        DatasetVersion snapshot = new DatasetVersion(dataset.datasetId(), dataset.tenantId(), nextVersion,
                dataset.layer(), dataset.targetAgentId(), cases, now, note);
        versions.put(nextVersion, snapshot);
        datasets.put(dataset.datasetId(), dataset.withVersion(nextVersion, now));
        return snapshot;
    }

    private DatasetVersion currentSnapshot(EvalDataset dataset) {
        NavigableMap<Integer, DatasetVersion> versions = versionsByDataset.get(dataset.datasetId());
        DatasetVersion snapshot = versions == null ? null : versions.get(dataset.latestVersion());
        if (snapshot == null) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "评测数据集当前版本缺失",
                    Map.<String, Object>of("datasetId", dataset.datasetId(), "version", dataset.latestVersion()));
        }
        return snapshot;
    }

    private EvalDataset findOwned(String tenantId, String datasetId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (datasetId == null || datasetId.isBlank()) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测数据集不存在",
                    Map.<String, Object>of("datasetId", ""));
        }
        EvalDataset dataset = datasets.get(datasetId);
        if (dataset == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测数据集不存在",
                    Map.<String, Object>of("datasetId", datasetId));
        }
        if (!dataset.tenantId().equals(tenantId)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权访问其他租户的评测数据集",
                    Map.<String, Object>of("tenantId", tenantId, "datasetId", datasetId));
        }
        return dataset;
    }

    private List<EvalCase> normalizeCases(List<EvalCase> cases) {
        if (cases == null || cases.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集至少需要一个评测用例",
                    Map.<String, Object>of("field", "cases"));
        }
        Set<String> seen = new HashSet<>();
        for (EvalCase evalCase : cases) {
            if (evalCase == null) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集包含空用例",
                        Map.<String, Object>of("field", "cases"));
            }
            if (!seen.add(evalCase.caseId())) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测用例标识重复",
                        Map.<String, Object>of("field", "cases", "caseId", evalCase.caseId()));
            }
        }
        return List.copyOf(cases);
    }
}
