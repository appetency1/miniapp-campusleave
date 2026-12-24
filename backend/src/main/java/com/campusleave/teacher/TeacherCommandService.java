package com.campusleave.teacher;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.common.NotificationService;
import com.campusleave.domain.entity.*;
import com.campusleave.domain.mapper.*;
import com.campusleave.security.CurrentUser;
import com.campusleave.service.LeaveTypeService;
import com.campusleave.student.EffectiveStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 教师端写操作（03_API §6.4 / §6.5 / §6.7 / §6.8 / §6.11）。
 *
 * <p>五个动作的共性，也是答辩要讲清的部分：
 * <ol>
 *   <li><b>先校验数据范围</b>：{{@link TeacherScopeService#assertStudentInScope}}，
 *       教师只能处理自己班级的学生，越权 40301</li>
 *   <li><b>再条件更新</b>：{@code WHERE id=? AND status='PENDING'}，
 *   rows != 1 就抛 40901。这是防并发重复审批的关键 ——
 *   两个教师同时点"通过"，只有一个人的 UPDATE 能命中</li>
 *   <li><b>写审批日志 + 通知学生</b>，三件事在同一事务里，要么全成要么全不成</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class TeacherCommandService {

    private static final java.time.format.DateTimeFormatter DT =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final TeacherScopeService scope;
    private final LeaveApplicationMapper applicationMapper;
    private final LeaveExtensionMapper extensionMapper;
    private final LeaveCheckinLogMapper checkinLogMapper;
    private final LeaveApprovalLogMapper approvalLogMapper;
    private final NotificationService notificationService;
    /** 请假类型字典（V1.4：通知文案里的类型名走 leave_type 表） */
    private final LeaveTypeService leaveTypeService;
    private final UserMapper userMapper;
    /**
     * 编程式事务：用于「正常结果要抛异常提示、但状态变更必须落库」的方法
     * （续假自动撤回、核验记录作废）。这些方法本身不能再挂 @Transactional，
     * 否则异常会把刚刚写入的状态一起回滚。
     */
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    // ==================== 6.4 批准 ====================

    @Transactional(rollbackFor = Exception.class)
    public void approve(Long applicationId, String comment) {
        LeaveApplication app = mustProcessable(applicationId);
        LocalDateTime now = LocalDateTime.now();
        boolean retroactive = app.getIsRetroactive() != null && app.getIsRetroactive() == 1;

        if (retroactive) {
            // #10 事后补假：批准即写成 COMPLETED（actual_end_time = 原定 end_time），
            // 不走"已通过 → 待销假"，避免补假一批准就变成逾期记录。
            int rows = applicationMapper.update(null,
                    Wrappers.<LeaveApplication>lambdaUpdate()
                            .set(LeaveApplication::getStatus, "COMPLETED")
                            .set(LeaveApplication::getApprovedByUserId, CurrentUser.requireUserId())
                            .set(LeaveApplication::getApprovedAt, now)
                            .set(LeaveApplication::getActualEndTime, app.getEndTime())
                            .set(LeaveApplication::getUpdatedAt, now)
                            .eq(LeaveApplication::getId, applicationId)
                            .eq(LeaveApplication::getStatus, "PENDING"));
            if (rows != 1) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请已被处理，请刷新");
            }
            log(applicationId, null, "APPROVE", "PENDING", "COMPLETED",
                    blankTo(comment, "同意（事后补假，批准即完成）"));
            notificationService.notifyStudent(app.getStudentId(), "LEAVE_APPROVED", "事后补假已通过",
                    TeacherQueryService.sceneLabel(app.getLeaveScene()) + " · " + typeName(app)
                            + " 的事后补假已通过，本次请假直接记为已完成", applicationId);
            return;
        }

        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "APPROVED")
                        .set(LeaveApplication::getApprovedByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getApprovedAt, now)
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, applicationId)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请已被处理，请刷新");
        }

        log(applicationId, null, "APPROVE", "PENDING", "APPROVED", blankTo(comment, "同意"));
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_APPROVED", "请假已通过",
                TeacherQueryService.sceneLabel(app.getLeaveScene()) + " · " + typeName(app)
                        + " 的请假申请已通过审批", applicationId);
    }

    // ==================== 6.5 驳回 ====================

    @Transactional(rollbackFor = Exception.class)
    public void reject(Long applicationId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "驳回理由必填");
        }
        LeaveApplication app = mustProcessable(applicationId);
        LocalDateTime now = LocalDateTime.now();

        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "REJECTED")
                        .set(LeaveApplication::getApprovedByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getApprovedAt, now)
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, applicationId)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请已被处理，请刷新");
        }

        // 驳回理由存进日志：主表没有 reject_reason 字段（02 §leave_application），
        // 学生端详情与后台列表都从 approval_log 取最近一条 REJECT 的 comment
        log(applicationId, null, "REJECT", "PENDING", "REJECTED", reason.trim());
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_REJECTED", "请假被驳回",
                "驳回理由：" + reason.trim(), applicationId);
    }

    // ==================== 6.7 续假批准 ====================

    /**
     * 续假批准。
     *
     * <p><b>为什么方法上不挂 @Transactional</b>：原实现整体一个事务，遇到
     * 「主申请已销假」时先 UPDATE 成 WITHDRAWN 再抛 BizException —— 异常把刚写的
     * 状态一起回滚，续假永远停在 PENDING。现在整段放进 transactionTemplate：
     * 锁序按约定先 leave_application、再 leave_extension；「自动撤回」作为正常结果提交，
     * 返回后再由方法外层抛 40901 提示。
     */
    public void approveExtension(Long extensionId, String comment) {
        LeaveExtension probe = extensionMapper.selectById(extensionId);
        if (probe == null) throw new BizException(ErrorCode.NOT_FOUND, "续假申请不存在");
        Long appId = probe.getApplicationId();

        String result = transactionTemplate.execute(s -> {
            // 锁序：application -> extension（与审批/销假/续假所有写路径一致，防死锁）
            LeaveApplication app = applicationMapper.selectOne(
                    Wrappers.<LeaveApplication>lambdaQuery()
                            .eq(LeaveApplication::getId, appId)
                            .last("FOR UPDATE"));
            LeaveExtension ext = extensionMapper.selectOne(
                    Wrappers.<LeaveExtension>lambdaQuery()
                            .eq(LeaveExtension::getId, extensionId)
                            .last("FOR UPDATE"));
            if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "原申请不存在");
            if (ext == null) throw new BizException(ErrorCode.NOT_FOUND, "续假申请不存在");
            assertAppInScope(app);

            if (!"PENDING".equals(ext.getStatus())) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该续假已被处理，请刷新");
            }
            if (!"APPROVED".equals(app.getStatus()) || app.getActualEndTime() != null) {
                // 主申请已销假 → 续假自动作废，本次事务正常提交（外层再抛提示，不回滚它）
                extensionMapper.update(null,
                        Wrappers.<LeaveExtension>lambdaUpdate()
                                .set(LeaveExtension::getStatus, "WITHDRAWN")
                                .set(LeaveExtension::getWithdrawReason, "原申请已完成，续假自动撤回")
                                .set(LeaveExtension::getWithdrawnAt, LocalDateTime.now())
                                .eq(LeaveExtension::getId, extensionId)
                                .eq(LeaveExtension::getStatus, "PENDING"));
                return "withdrawn";
            }
            // 下界校验：续假后的结束时间必须晚于当前批准结束时间（审批期间主申请可能已变更）
            if (ext.getRequestedEndTime() == null || !ext.getRequestedEndTime().isAfter(app.getEndTime())) {
                throw new BizException(ErrorCode.TIME_INVALID,
                        "续假后的结束时间必须晚于当前批准的结束时间，请驳回并让学生重新申请");
            }

            // 复查延长后是否与该学生的其他有效申请重叠（03 §6.7 第 3 步）
            assertNoOverlap(app, ext.getRequestedEndTime());

            LocalDateTime now = LocalDateTime.now();
            int rows = extensionMapper.update(null,
                    Wrappers.<LeaveExtension>lambdaUpdate()
                            .set(LeaveExtension::getStatus, "APPROVED")
                            .set(LeaveExtension::getReviewerId, CurrentUser.requireUserId())
                            .set(LeaveExtension::getReviewedAt, now)
                            .set(LeaveExtension::getReviewComment, blankTo(comment, "同意延长"))
                            .eq(LeaveExtension::getId, extensionId)
                            .eq(LeaveExtension::getStatus, "PENDING"));
            if (rows != 1) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该续假已被处理，请刷新");
            }

            applicationMapper.update(null,
                    Wrappers.<LeaveApplication>lambdaUpdate()
                            .set(LeaveApplication::getEndTime, ext.getRequestedEndTime())
                            .set(LeaveApplication::getUpdatedAt, now)
                            .eq(LeaveApplication::getId, app.getId()));

            log(app.getId(), extensionId, "EXTENSION_APPROVE", "PENDING", "APPROVED",
                    blankTo(comment, "同意延长"));
            notificationService.notifyStudent(app.getStudentId(), "EXTENSION_APPROVED", "续假已通过",
                    "请假结束时间延长至 " + ext.getRequestedEndTime().format(DT), app.getId());
            return "approved";
        });
        if ("withdrawn".equals(result)) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "原申请已完成，该续假已自动撤回");
        }
    }

    // ==================== 6.8 续假驳回 ====================

    /** 续假驳回：同样按 application → extension 锁序，避免与销假/批准并发互相等待。 */
    public void rejectExtension(Long extensionId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "驳回理由必填");
        }
        LeaveExtension probe = extensionMapper.selectById(extensionId);
        if (probe == null) throw new BizException(ErrorCode.NOT_FOUND, "续假申请不存在");
        Long appId = probe.getApplicationId();

        transactionTemplate.executeWithoutResult(s -> {
            LeaveApplication app = applicationMapper.selectOne(
                    Wrappers.<LeaveApplication>lambdaQuery()
                            .eq(LeaveApplication::getId, appId)
                            .last("FOR UPDATE"));
            LeaveExtension ext = extensionMapper.selectOne(
                    Wrappers.<LeaveExtension>lambdaQuery()
                            .eq(LeaveExtension::getId, extensionId)
                            .last("FOR UPDATE"));
            if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "原申请不存在");
            if (ext == null) throw new BizException(ErrorCode.NOT_FOUND, "续假申请不存在");
            assertAppInScope(app);

            if (!"PENDING".equals(ext.getStatus())) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该续假已被处理，请刷新");
            }

            int rows = extensionMapper.update(null,
                    Wrappers.<LeaveExtension>lambdaUpdate()
                            .set(LeaveExtension::getStatus, "REJECTED")
                            .set(LeaveExtension::getReviewerId, CurrentUser.requireUserId())
                            .set(LeaveExtension::getReviewedAt, LocalDateTime.now())
                            .set(LeaveExtension::getReviewComment, reason.trim())
                            .eq(LeaveExtension::getId, extensionId)
                            .eq(LeaveExtension::getStatus, "PENDING"));
            if (rows != 1) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该续假已被处理，请刷新");
            }

            log(app.getId(), extensionId, "EXTENSION_REJECT", "PENDING", "REJECTED", reason.trim());
            notificationService.notifyStudent(app.getStudentId(), "EXTENSION_REJECTED", "续假被驳回",
                    "驳回理由：" + reason.trim(), app.getId());
        });
    }

    // ==================== 6.11 核验通过 / 驳回 ====================

    /**
     * 人工核验。
     *
     * <p>APPROVE 的语义是"学生确实回校了，只是定位没打准"，所以直接把主申请完成；
     * REJECT 的语义是"还不能算回校"，主申请保持 APPROVED，学生可以重新定位或再申请核验。
     */
    /**
     * 人工核验。
     *
     * <p>APPROVE 的语义是"学生确实回校了，只是定位没打准"，所以直接把主申请完成；
     * REJECT 的语义是"还不能算回校"，主申请保持 APPROVED，学生可以重新定位或再申请核验。
     *
     * <p><b>为什么方法上不挂 @Transactional</b>：原实现在「主申请已被自助销假」时
     * 先把核验记录置 VOID 再抛 BizException，异常把 VOID 一起回滚 —— 记录永远停在
     * PENDING_REVIEW，教师待核验列表刷不掉。现在写库整段放进 transactionTemplate，
     * 「已作废」作为正常结果返回 false，再由外层抛提示异常。
     */
    public void reviewCheckin(Long checkinId, String action, String comment) {
        LeaveCheckinLog logRow = checkinLogMapper.selectById(checkinId);
        if (logRow == null) throw new BizException(ErrorCode.NOT_FOUND, "核验记录不存在");

        LeaveApplication app = applicationMapper.selectById(logRow.getApplicationId());
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        assertAppInScope(app);

        if (!"PENDING_REVIEW".equals(logRow.getReviewStatus())) {
            throw new BizException(ErrorCode.CHECKIN_NOT_PROCESSABLE,
                    "该记录已处理（" + logRow.getReviewStatus() + "），不能重复核验");
        }

        // 枚举必须显式校验：之前用 "APPROVE".equalsIgnoreCase(action) 判断，
        // action 传 null 或拼错（如 approved:true）会静默走「驳回」分支 ——
        // 教师点"通过"却把学生判成未通过，且接口仍返回 200。
        if (!"APPROVE".equalsIgnoreCase(action) && !"REJECT".equalsIgnoreCase(action)) {
            throw new BizException(ErrorCode.BAD_PARAM, "核验动作只能是 APPROVE 或 REJECT");
        }
        boolean approve = "APPROVE".equalsIgnoreCase(action);

        Boolean done = transactionTemplate.execute(s -> {
            // 锁序：先 application 再 checkin_log（与销假完成一致，避免与自助销假互锁）
            LeaveApplication lockedApp = applicationMapper.selectOne(
                    Wrappers.<LeaveApplication>lambdaQuery()
                            .eq(LeaveApplication::getId, logRow.getApplicationId())
                            .last("FOR UPDATE"));
            if (lockedApp == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
            assertAppInScope(lockedApp);
            LeaveCheckinLog lockedLog = checkinLogMapper.selectOne(
                    Wrappers.<LeaveCheckinLog>lambdaQuery()
                            .eq(LeaveCheckinLog::getId, checkinId)
                            .last("FOR UPDATE"));
            if (lockedLog == null) throw new BizException(ErrorCode.NOT_FOUND, "核验记录不存在");
            if (!"PENDING_REVIEW".equals(lockedLog.getReviewStatus())) {
                throw new BizException(ErrorCode.CHECKIN_NOT_PROCESSABLE,
                        "该记录已处理（" + lockedLog.getReviewStatus() + "），不能重复核验");
            }
            return doReviewCheckin(lockedLog, lockedApp, approve, comment);
        });
        if (!Boolean.TRUE.equals(done)) {
            throw new BizException(ErrorCode.CHECKIN_NOT_PROCESSABLE,
                    "该申请已完成销假，本条核验记录已作废");
        }
    }

    /**
     * reviewCheckin 的事务体。返回 false 表示「主申请已被自助销假，本记录已作废」——
     * 作废是正常业务结果，必须提交后再由调用方抛提示，不能在这里抛异常回滚。
     */
    private boolean doReviewCheckin(LeaveCheckinLog logRow, LeaveApplication app,
                                    boolean approve, String comment) {
        Long checkinId = logRow.getId();
        LocalDateTime now = LocalDateTime.now();

        int rows = checkinLogMapper.update(null,
                Wrappers.<LeaveCheckinLog>lambdaUpdate()
                        .set(LeaveCheckinLog::getReviewStatus, approve ? "APPROVED" : "REJECTED")
                        .set(LeaveCheckinLog::getReviewerId, CurrentUser.requireUserId())
                        .set(LeaveCheckinLog::getReviewedAt, now)
                        .set(LeaveCheckinLog::getClosedAt, now)
                        .set(LeaveCheckinLog::getReviewComment, blankTo(comment, approve ? "核验通过" : "核验驳回"))
                        .eq(LeaveCheckinLog::getId, checkinId)
                        .eq(LeaveCheckinLog::getReviewStatus, "PENDING_REVIEW"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该记录已被处理，请刷新");
        }

        if (!approve) {
            // 用 MANUAL_REVIEW（ck_log_action 只允许这些枚举值），驳回靠 comment 与 new_status 区分
            log(app.getId(), null, "MANUAL_REVIEW", "APPROVED", "APPROVED",
                    blankTo(comment, "核验驳回，学生可重新定位"));
            notificationService.notifyStudent(app.getStudentId(), "CHECKIN_RESULT", "销假核验未通过",
                    blankTo(comment, "核验未通过，请重新定位销假或再次申请核验"), app.getId());
            return true;
        }

        // 通过：主申请 → COMPLETED（条件更新，防止学生在此刻自助销假造成双完成）
        //
        // 完成时间取「学生提交核验的时刻」（leave_checkin_log.check_time），不是教师点通过的时刻：
        // 学生周五回校当场申请核验、辅导员周一才审，按教师时间算会把学生记成逾期两天，
        // delay_minutes 与逾期统计一起被污染（01 §16）。
        LocalDateTime completedAt = logRow.getCheckTime() != null ? logRow.getCheckTime() : now;
        EffectiveStatus es = EffectiveStatus.of(app, completedAt);
        boolean overdue = es == EffectiveStatus.OVERDUE;
        int delayMinutes = overdue ? (int) Math.max(0, Duration.between(app.getEndTime(), completedAt).toMinutes()) : 0;

        int ok = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "COMPLETED")
                        .set(LeaveApplication::getActualEndTime, completedAt)
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, app.getId())
                        .eq(LeaveApplication::getStatus, "APPROVED")
                        .isNull(LeaveApplication::getActualEndTime));
        if (ok != 1) {
            // 主申请已经不是 APPROVED（学生刚自助销假）→ 本记录置 VOID 并提交。
            // ck_checkin_closed 约束要求非 NONE/PENDING_REVIEW 时 closed_at 非空，这里必须补。
            checkinLogMapper.update(null,
                    Wrappers.<LeaveCheckinLog>lambdaUpdate()
                            .set(LeaveCheckinLog::getReviewStatus, "VOID")
                            .set(LeaveCheckinLog::getCloseReason, "SUPERSEDED_BY_SELF_CHECKIN")
                            .set(LeaveCheckinLog::getClosedAt, now)
                            .eq(LeaveCheckinLog::getId, checkinId)
                            .eq(LeaveCheckinLog::getReviewStatus, "APPROVED"));
            return false;
        }

        // 逾期快照写在通过的这条记录上（01 §4.3 要求完成时记录是否逾期）
        checkinLogMapper.update(null,
                Wrappers.<LeaveCheckinLog>lambdaUpdate()
                        .set(LeaveCheckinLog::getOverdueAtCompletion, overdue ? 1 : 0)
                        .set(LeaveCheckinLog::getDelayMinutes, delayMinutes)
                        .eq(LeaveCheckinLog::getId, checkinId));

        // 同一申请下其他待核验记录一并作废。
        // close_reason 必须用 02 §12.4 的白名单值（schema 的 ck_checkin_close_reason 会校验）：
        // 这里语义是「人工核验流程已正常结束，其余待审记录随之关闭」→ MANUAL_REVIEW_COMPLETED。
        // 之前写成 SUPERSEDED_BY_MANUAL_REVIEW，不在白名单内，一旦命中就是 SQL 约束违反 500。
        checkinLogMapper.update(null,
                Wrappers.<LeaveCheckinLog>lambdaUpdate()
                        .set(LeaveCheckinLog::getReviewStatus, "VOID")
                        .set(LeaveCheckinLog::getCloseReason, "MANUAL_REVIEW_COMPLETED")
                        .set(LeaveCheckinLog::getClosedAt, now)
                        .eq(LeaveCheckinLog::getApplicationId, app.getId())
                        .eq(LeaveCheckinLog::getReviewStatus, "PENDING_REVIEW")
                        .ne(LeaveCheckinLog::getId, checkinId));

        // 完成即撤回待审续假
        extensionMapper.update(null,
                Wrappers.<LeaveExtension>lambdaUpdate()
                        .set(LeaveExtension::getStatus, "WITHDRAWN")
                        .set(LeaveExtension::getWithdrawReason, "原申请已完成，续假自动撤回")
                        .set(LeaveExtension::getWithdrawnAt, now)
                        .eq(LeaveExtension::getApplicationId, app.getId())
                        .eq(LeaveExtension::getStatus, "PENDING"));

        log(app.getId(), null, "MANUAL_REVIEW", "APPROVED", "COMPLETED",
                blankTo(comment, "人工核验通过" + (overdue ? "（逾期 " + delayMinutes + " 分钟）" : "")));
        notificationService.notifyStudent(app.getStudentId(), "CHECKIN_RESULT", "销假核验通过",
                "人工核验已通过，本次请假已完成", app.getId());
        return true;
    }

    // ==================== 内部工具 ====================

    /** 请假类型名称：优先用提交时快照（类型改名不改写历史），老数据回退字典 */
    private String typeName(LeaveApplication app) {
        if (app.getLeaveTypeName() != null && !app.getLeaveTypeName().isBlank()) {
            return app.getLeaveTypeName();
        }
        return leaveTypeService.label(app.getLeaveType());
    }

    /**
     * #17 数据范围：申请快照里的审批辅导员是当前教师时放行（学生转班后旧申请仍归原辅导员），
     * 否则回退到当前班级范围校验。
     */
    private void assertAppInScope(LeaveApplication app) {
        Long me = CurrentUser.requireUserId();
        if (app != null && app.getApproverTeacherId() != null && app.getApproverTeacherId().equals(me)) {
            return;
        }
        scope.assertStudentInScope(app == null ? null : app.getStudentId());
    }

    /**
     * 撤销批准（#17 误批纠错）：仅「待开始」或「开始后 2 小时内」的已批准申请可撤销；
     * 状态退回 PENDING 并通知学生，其待审续假一并撤回。
     */
    public void revokeApprove(Long applicationId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "撤销理由必填");
        }
        transactionTemplate.executeWithoutResult(s -> {
            LeaveApplication app = applicationMapper.selectOne(
                    Wrappers.<LeaveApplication>lambdaQuery()
                            .eq(LeaveApplication::getId, applicationId)
                            .last("FOR UPDATE"));
            if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
            assertAppInScope(app);
            if (!"APPROVED".equals(app.getStatus()) || app.getActualEndTime() != null) {
                throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有已批准且尚未销假的申请可以撤销批准");
            }
            LocalDateTime now = LocalDateTime.now();
            EffectiveStatus es = EffectiveStatus.of(app, now);
            boolean allowed = es == EffectiveStatus.WAITING_START
                    || (es == EffectiveStatus.IN_PROGRESS && !now.isAfter(app.getStartTime().plusHours(2)));
            if (!allowed) {
                throw new BizException(ErrorCode.ACTION_NOT_ALLOWED,
                        "只有未开始或开始 2 小时内的已批准申请可以撤销批准");
            }
            int rows = applicationMapper.update(null,
                    Wrappers.<LeaveApplication>lambdaUpdate()
                            .set(LeaveApplication::getStatus, "PENDING")
                            .set(LeaveApplication::getApprovedByUserId, null)
                            .set(LeaveApplication::getApprovedAt, null)
                            .set(LeaveApplication::getUpdatedAt, now)
                            .eq(LeaveApplication::getId, applicationId)
                            .eq(LeaveApplication::getStatus, "APPROVED")
                            .isNull(LeaveApplication::getActualEndTime));
            if (rows != 1) {
                throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请状态已变化，请刷新");
            }
            List<LeaveExtension> exts = extensionMapper.selectList(
                    Wrappers.<LeaveExtension>lambdaQuery()
                            .eq(LeaveExtension::getApplicationId, applicationId)
                            .eq(LeaveExtension::getStatus, "PENDING"));
            for (LeaveExtension e : exts) {
                extensionMapper.update(null,
                        Wrappers.<LeaveExtension>lambdaUpdate()
                                .set(LeaveExtension::getStatus, "WITHDRAWN")
                                .set(LeaveExtension::getWithdrawReason, "原申请批准已撤销，续假自动撤回")
                                .set(LeaveExtension::getWithdrawnAt, now)
                                .eq(LeaveExtension::getId, e.getId())
                                .eq(LeaveExtension::getStatus, "PENDING"));
                log(applicationId, e.getId(), "AUTO_WITHDRAW_EXTENSION", "PENDING", "WITHDRAWN",
                        "原申请批准已撤销，续假自动撤回");
            }
            log(applicationId, null, "REVOKE_APPROVE", "APPROVED", "PENDING", reason.trim());
            notificationService.notifyStudent(app.getStudentId(), "LEAVE_REVOKED", "请假批准已撤销",
                    "辅导员撤销了批准，申请退回待审批。原因：" + reason.trim(), applicationId);
        });
    }



    /** 取申请 + 校验范围 + 校验仍可审批 */
    private LeaveApplication mustProcessable(Long applicationId) {
        LeaveApplication app = applicationMapper.selectById(applicationId);
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        assertAppInScope(app);
        if (!"PENDING".equals(app.getStatus())) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有待审批的申请可以审批");
        }
        return app;
    }

    /** 续假延长后不能与该学生其他有效申请重叠（40903） */
    private void assertNoOverlap(LeaveApplication app, LocalDateTime newEnd) {
        Long count = applicationMapper.selectCount(
                Wrappers.<LeaveApplication>lambdaQuery()
                        .eq(LeaveApplication::getStudentId, app.getStudentId())
                        .ne(LeaveApplication::getId, app.getId())
                        .in(LeaveApplication::getStatus, List.of("PENDING", "APPROVED"))
                        .lt(LeaveApplication::getStartTime, newEnd)
                        .gt(LeaveApplication::getEndTime, app.getStartTime()));
        if (count != null && count > 0) {
            throw new BizException(ErrorCode.TIME_OVERLAP, "延长后的时间与该学生的其他请假重叠");
        }
    }

    private void log(Long applicationId, Long extensionId, String action,
                     String oldStatus, String newStatus, String comment) {
        LeaveApprovalLog row = new LeaveApprovalLog();
        row.setApplicationId(applicationId);
        row.setExtensionId(extensionId);
        row.setOperatorId(CurrentUser.requireUserId());
        row.setAction(action);
        row.setOldStatus(oldStatus);
        row.setNewStatus(newStatus);
        row.setComment(comment);
        row.setCreatedAt(LocalDateTime.now());
        approvalLogMapper.insert(row);
    }


    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }
}
