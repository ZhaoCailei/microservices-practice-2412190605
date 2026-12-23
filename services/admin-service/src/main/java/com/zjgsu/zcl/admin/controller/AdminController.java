package com.zjgsu.zcl.admin.controller;

import com.zjgsu.zcl.admin.model.AuditRecord;
import com.zjgsu.zcl.admin.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 审核服务的对外接口。Controller 只负责 HTTP：
 * 接参数 → 调 Service → 把异常翻译成状态码。业务规则全部在 {@link AuditService}。
 */
@RestController
@RequestMapping("/api/admin/audits")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    /** 实例标识：优先取 compose 注入的 INSTANCE_ID，便于核对请求实际落到哪个实例 */
    private final String instanceId = System.getenv().getOrDefault("INSTANCE_ID",
            System.getenv().getOrDefault("HOSTNAME", "local"));

    private final AuditService auditService;

    public AdminController(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 审核失物：成功 200；参数不合法 400；重复审核 409 */
    @PostMapping
    public ResponseEntity<?> auditItem(@RequestBody AuditRecord record) {
        try {
            AuditRecord saved = auditService.audit(record);
            log.info("instance={} 审核写入成功: auditRecordId={}, lostItemId={}, status={}",
                    instanceId, saved.getId(), saved.getLostItemId(), saved.getStatus());
            return ResponseEntity.ok(saved);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
        }
    }

    /** 查询全部审核记录 */
    @GetMapping
    public ResponseEntity<List<AuditRecord>> list() {
        List<AuditRecord> records = auditService.findAll();
        log.info("instance={} 审核列表查询: count={}", instanceId, records.size());
        return ResponseEntity.ok(records);
    }

    /** 按失物 ID 查审核结论：没有记录返回 404 */
    @GetMapping("/{lostItemId}")
    public ResponseEntity<AuditRecord> getByLostItemId(@PathVariable Long lostItemId) {
        return auditService.findByLostItemId(lostItemId)
                .map(record -> {
                    log.info("instance={} 审核查询: lostItemId={}, found=true, status={}",
                            instanceId, lostItemId, record.getStatus());
                    return ResponseEntity.ok(record);
                })
                .orElseGet(() -> {
                    log.info("instance={} 审核查询: lostItemId={}, found=false", instanceId, lostItemId);
                    return ResponseEntity.notFound().build();
                });
    }
}
