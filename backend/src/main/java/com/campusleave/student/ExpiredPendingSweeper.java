package com.campusleave.student;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.NotificationService;
import com.campusleave.domain.entity.LeaveApplication;
import com.campusleave.domain.entity.LeaveApprovalLog;
import com.campusleave.domain.entity.User;
import com.campusleave.domain.mapper.LeaveApplicationMapper;
import com.campusleave.domain.mapper.LeaveApprovalLogMapper;
import com.campusleave.domain.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

/**
 * #9 PENDING 超时出口（V1.9）。
 *
 * <p>规则：到请假结束时间仍停在 PENDING（辅导员一直没批）的申请，不再永久挂成
 * 「待审批」—— 每 15 秒扫描一次，自动关闭为 WITHDRAWN（原因写明超时未审批），
 * 写审批日志（AUTO_EXPIRE）并通知学生；学生可重新提交，整段已结束的时段走事后补假。
 *
 * <p>状态复用既有持久态 WITHDRAWN（不新增第 7 个状态，避免把状态机、展示态、
 * 论文口径全部牵连改动）；与人工撤回同态，语义都是「本次申请未生效」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExpiredPendingSweeper {

    private final LeaveApplicationMapper applicationMapper;
    private final LeaveApprovalLogMapper approvalLogMapper;
    private final NotificationService notificationService;
    private final UserMapper userMapper;
    private final TransactionTemplate transactionTemplate;

    @Scheduled(fixedDelay = 15000, initialDelay = 8000)
    public void sweep() {
        try {
            LocalDateTime now = LocalDateTime.now();
            // 一次最多处理 50 条，避免单轮占用过久
            List<LeaveApplication> expired = applicationMapper.selectList(
                    Wrappers.<LeaveApplication>lambdaQuery()
                            .eq(LeaveApplication::getStatus, "PENDING")
                            .le(LeaveApplication::getEndTime, now)
                            .orderByAsc(LeaveApplication::getEndTime)
                            .last("LIMIT 50"));
            if (expired.isEmpty()) return;

            // 系统动作没有登录人：日志操作人记在首个管理员账号上（与日志表 FK 对齐）
            User admin = userMapper.selectOne(Wrappers.<User>lambdaQuery()
                    .eq(User::getRole, "ADMIN").orderByAsc(User::getId).last("LIMIT 1"));
            Long operatorId = admin == null ? null : admin.getId();
            if (operatorId == null) return;

            for (LeaveApplication row : expired) {
                try {
                    transactionTemplate.executeWithoutResult(s -> closeOne(row, operatorId, now));
                } catch (Exception e) {
                    // 单条失败不影响其他；下轮再扫
                    log.warn("expire pending failed: id={} err={}", row.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("expired pending sweep failed: {}", e.getMessage());
        }
    }

    private void closeOne(LeaveApplication row, Long operatorId, LocalDateTime now) {
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "WITHDRAWN")
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, row.getId())
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) return;

        LeaveApprovalLog logRow = new LeaveApprovalLog();
        logRow.setApplicationId(row.getId());
        logRow.setOperatorId(operatorId);
        logRow.setAction("AUTO_EXPIRE");
        logRow.setOldStatus("PENDING");
        logRow.setNewStatus("WITHDRAWN");
        logRow.setComment("超时未审批，系统自动关闭");
        logRow.setCreatedAt(now);
        approvalLogMapper.insert(logRow);

        notificationService.notifyStudent(row.getStudentId(), "APPLICATION_EXPIRED",
                "申请已超时自动关闭",
                "辅导员未在请假结束前完成审批，本申请已自动关闭；如仍需要，可重新提交（已结束的时段可按事后补假提交）",
                row.getId());
    }
}
