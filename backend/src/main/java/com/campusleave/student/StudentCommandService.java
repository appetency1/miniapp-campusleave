package com.campusleave.student;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.common.NotificationService;
import com.campusleave.domain.entity.*;
import com.campusleave.domain.mapper.*;
import com.campusleave.security.CurrentUser;
import com.campusleave.service.LeaveTypeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 学生端写操作（M3 核心）。
 *
 * <p>覆盖 03_API §5.2 提交申请、§5.5 撤回、§5.6 取消、§5.7 校内确认、§5.8 GPS 销假、
 * §5.9 申请人工核验、§5.10 申请续假、§5.11 撤回续假。
 *
 * <p><b>三条贯穿全类的设计原则</b>（答辩可讲）：
 * <ol>
 *   <li><b>条件更新做状态守卫</b>：不先查后改（有并发窗口），而是
 *       {@code UPDATE ... WHERE status = 期望值}，看影响行数是否为 1。
 *       0 行说明状态已被别人改掉 → 40901「状态冲突，请刷新后重试」。</li>
 *   <li><b>完成销假必做三个副作用</b>：关闭历史 GPS 失败记录、把待核验记录置 VOID、
 *       自动撤回待审续假。三件事必须在一个事务里，否则会出现"已销假但还有待核验"的脏数据。</li>
 *   <li><b>写操作都留痕</b>：每次状态变化往 leave_approval_log 写一条，
 *       详情页时间轴和审计都靠它。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StudentCommandService {

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 合法场景枚举（与 03_API 字典一致，前端下拉框同源） */
    private static final Set<String> SCENES = Set.of("OFF_CAMPUS", "ON_CAMPUS");
    /** 材料类型白名单：为空时落 OTHER */
    private static final Set<String> MATERIAL_TYPES = Set.of("MEDICAL_PROOF", "LEAVE_FORM", "OTHER");
    /** 合法上传路径：/files/yyyy/MM/<字母数字下划线连字符>.<jpg|jpeg|png|pdf> */
    private static final java.util.regex.Pattern FILE_URL_PATTERN =
            java.util.regex.Pattern.compile("^/files/\\d{4}/\\d{2}/[A-Za-z0-9_-]+\\.(jpg|jpeg|png|pdf)$");

    private final ClassInfoMapper classMapper;
    private final TeacherClassMapper teacherClassMapper;
    private final StudentProfileMapper studentMapper;
    private final TeacherProfileMapper teacherProfileMapper;
    private final UserMapper userMapper;
    private final NotificationService notificationService;
    private final LeaveApplicationMapper applicationMapper;
    private final LeaveExtensionMapper extensionMapper;
    private final LeaveMaterialMapper materialMapper;
    private final LeaveCheckinLogMapper checkinLogMapper;
    private final LeaveApprovalLogMapper approvalLogMapper;
    private final SystemConfigMapper configMapper;
    /** 上传归属登记（V1.8）：材料/佐证必须是本人上传的文件 */
    private final UploadedFileMapper uploadedFileMapper;
    /** 按日申请编号计数器（V1.8）：原子取号替代 count+重试，防并发撞号 */
    private final DailyApplicationSeqMapper dailySeqMapper;
    private final StudentQueryService queryService;
    /** 销假完成的事务边界（独立 Bean，避免类内自调用导致 @Transactional 失效） */
    private final CheckinCompletionService completionService;
    /** 请假类型字典（V1.4：合法性由 leave_type 表决定，不再写死 SICK/PERSONAL/OTHER） */
    private final LeaveTypeService leaveTypeService;

    // ==================== 5.2 提交申请 ====================

    /**
     * 提交请假申请。
     *
     * <p>校验顺序严格照 03_API §5.2（任一失败即返回，不做无用功）：
     * 学生资料完整 → 班级有辅导员 → 时间合法 → 不早于当前 → 无时间重叠 → 查重。
     */
    @Transactional
    public Map<String, Object> submit(SubmitApplicationRequest req) {
        StudentProfile sp = queryService.currentStudent();

        // ① 解析审批辅导员（user.id）写入快照。
        //    #12 辅导员单点：未配置辅导员（或档案缺失）不再拒绝提交，approver_teacher_id 留空
        //    → 申请进入管理员待办池，由管理员代批；停用辅导员时管理员操作会清空其待办归属。
        ClassInfo cls = classMapper.selectById(sp.getClassId());
        if (cls == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "班级信息不存在");
        }
        TeacherClass tc = teacherClassMapper.selectOne(
                Wrappers.<TeacherClass>lambdaQuery().eq(TeacherClass::getClassId, cls.getId()));
        Long approverUserId = null;
        if (tc != null) {
            TeacherProfile tp = teacherProfileMapper.selectById(tc.getTeacherId());
            if (tp != null) approverUserId = tp.getUserId();
        }

        // ② 枚举校验：不能只靠前端下拉框，接口是可以被直接调用的。
        //    leave_scene 有 DB CHECK 兜底（会变成 500）；leave_type 是字典表驱动的
        //    （V1.4 删掉了固定 CHECK），这里必须在服务层挡住不存在/已停用的类型。
        if (!SCENES.contains(req.getLeaveScene())) {
            throw new BizException(ErrorCode.BAD_PARAM, "请假场景只能是 OFF_CAMPUS 或 ON_CAMPUS");
        }
        leaveTypeService.assertUsable(req.getLeaveType());

        // ③ 时间解析与合法性
        LocalDateTime start = parseTime(req.getStartTime());
        LocalDateTime end = parseTime(req.getEndTime());
        LocalDateTime now = LocalDateTime.now();
        if (!end.isAfter(start)) {
            throw new BizException(ErrorCode.TIME_INVALID, "结束时间必须晚于开始时间");
        }
        // #10 事后补假：整段都已结束（end <= now）自动判定为补假；开始在过去但还没结束仍拒
        boolean retroactive = false;
        if (start.isBefore(now)) {
            if (!end.isAfter(now)) {
                retroactive = true;
            } else {
                throw new BizException(ErrorCode.TIME_INVALID,
                        "开始时间不能早于当前时间（只有已经结束的时段可提交事后补假）");
            }
        }

        // ③ 校内请假单次最长 ON_CAMPUS_MAX_HOURS（默认 24 小时）：校内场景不要求 GPS 定位、
        //    结束时点一下就能销假，不设上限等于整个定位销假设计可以被"填成校内"绕过（01 §11）。
        if ("ON_CAMPUS".equals(req.getLeaveScene())) {
            int maxHours = intConfig("ON_CAMPUS_MAX_HOURS", 24);
            if (java.time.Duration.between(start, end).toMinutes() > maxHours * 60L) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "校内请假单次最长 " + maxHours + " 小时，超过请选择离校请假");
            }
        }

        // #14 长假分级：单次超过 MAX_LEAVE_DAYS（默认 7 天）不放开线上直达，提示走线下学院审批
        int maxLeaveDays = intConfig("MAX_LEAVE_DAYS", 7);
        if (java.time.Duration.between(start, end).compareTo(java.time.Duration.ofDays(maxLeaveDays)) > 0) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED,
                    "单次请假最长 " + maxLeaveDays + " 天：超过需线下学院审批，取得同意后由管理员代录");
        }

        // 病假超过 2 天必须附材料（诊断证明等）——防止只写"病假"不交凭证
        if ("SICK".equals(req.getLeaveType())
                && java.time.Duration.between(start, end).compareTo(java.time.Duration.ofHours(48)) > 0) {
            boolean hasMaterial = req.getMaterials() != null && req.getMaterials().stream()
                    .anyMatch(m -> m != null && m.getFileUrl() != null && !m.getFileUrl().isBlank());
            if (!hasMaterial) {
                throw new BizException(ErrorCode.BAD_PARAM, "病假超过 2 天必须上传诊断证明等材料");
            }
        }

        // ③ 离校必须写清去向（辅导员要知道人往哪去，安全兜底）
        if ("OFF_CAMPUS".equals(req.getLeaveScene())
                && (req.getDestination() == null || req.getDestination().trim().length() < 2)) {
            throw new BizException(ErrorCode.BAD_PARAM, "离校请假必须填写去向");
        }

        // ④ 与本人有效申请（PENDING / APPROVED）不得重叠
        //    重叠判定：start < 已有.end && end > 已有.start
        //
        //    先锁学生行再查（02 §18.1）：只做 selectCount 的话，两个并发提交会同时查到 0 条、
        //    然后各自插入成功 —— application_no 不同，唯一键拦不住，结果就是两条重叠的申请。
        //    FOR UPDATE 让同一学生的提交串行化，第二个请求会等第一个提交完再检查，从而看到新数据。
        studentMapper.selectOne(Wrappers.<StudentProfile>lambdaQuery()
                .eq(StudentProfile::getId, sp.getId())
                .last("FOR UPDATE"));

        // ④-a 存在「逾期未销假」的申请时禁止提交新申请（01 §18 / §42 补充）：
        //      逾期不是只挂个红标 —— 不处理完旧账（销假 / 续假 / 人工核验）不许再开新假。
        //      判定口径与 EffectiveStatus.OVERDUE 完全一致：APPROVED + actual_end_time IS NULL + end_time <= now。
        Long overdue = applicationMapper.selectCount(
                Wrappers.<LeaveApplication>lambdaQuery()
                        .eq(LeaveApplication::getStudentId, sp.getId())
                        .eq(LeaveApplication::getStatus, "APPROVED")
                        .isNull(LeaveApplication::getActualEndTime)
                        .le(LeaveApplication::getEndTime, now));
        if (overdue != null && overdue > 0) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED,
                    "你有一条已逾期未销假的请假，请先完成销假（或申请续假）后再提交新申请");
        }

        Long overlap = applicationMapper.selectCount(
                Wrappers.<LeaveApplication>lambdaQuery()
                        .eq(LeaveApplication::getStudentId, sp.getId())
                        .in(LeaveApplication::getStatus, List.of("PENDING", "APPROVED"))
                        .lt(LeaveApplication::getStartTime, end)
                        .gt(LeaveApplication::getEndTime, start));
        if (overlap != null && overlap > 0) {
            throw new BizException(ErrorCode.TIME_OVERLAP);
        }

        // 待审续假虽未生效，但批准后会把区间延长到 requested_end_time：
        // 新申请若落进这段"可能延长"的区间，续假批准时必然撞重叠卡死（40903）。
        List<LeaveExtension> pendExts = extensionMapper.selectList(
                Wrappers.<LeaveExtension>lambdaQuery()
                        .eq(LeaveExtension::getStatus, "PENDING")
                        .inSql(LeaveExtension::getApplicationId,
                                "SELECT id FROM leave_application WHERE student_id = " + sp.getId()
                                        + " AND status = 'APPROVED'"));
        for (LeaveExtension e : pendExts) {
            LeaveApplication base = applicationMapper.selectById(e.getApplicationId());
            if (base != null && e.getRequestedEndTime() != null
                    && start.isBefore(e.getRequestedEndTime())
                    && end.isAfter(base.getStartTime())) {
                throw new BizException(ErrorCode.TIME_OVERLAP,
                        "与待审批的续假区间可能重叠，请等续假处理后再提交");
            }
        }

        // ⑤ 落库（application_no 唯一，冲突时重试）
        LeaveApplication app = new LeaveApplication();
        app.setStudentId(sp.getId());
        app.setStudentClassId(sp.getClassId());
        app.setLeaveScene(req.getLeaveScene());
        app.setLeaveType(req.getLeaveType());
        app.setLeaveTypeName(leaveTypeService.label(req.getLeaveType()));
        app.setIsRetroactive(retroactive ? 1 : 0);
        app.setAdminOverride(0);
        app.setApproverTeacherId(approverUserId);
        app.setStartTime(start);
        app.setEndTime(end);
        app.setReason(req.getReason().trim());
        app.setDestination(req.getDestination());
        app.setContactPhone(req.getContactPhone());
        app.setStatus("PENDING");
        app.setCreatedAt(now);
        app.setUpdatedAt(now);

        insertWithRetryNo(app);

        // ⑤ 材料（选填）：fileUrl 必须形如 /files/yyyy/MM/uuid.ext 且是本人上传的（V1.8）
        if (req.getMaterials() != null) {
            for (SubmitApplicationRequest.MaterialItem m : req.getMaterials()) {
                if (m == null || m.getFileUrl() == null || m.getFileUrl().isBlank()) continue;
                if (!ownsFile(m.getFileUrl(), sp.getUserId())) {
                    throw new BizException(ErrorCode.BAD_PARAM, "材料文件无效或不属于当前账号，请重新上传");
                }
            }
            for (SubmitApplicationRequest.MaterialItem m : req.getMaterials()) {
                if (m == null || m.getFileUrl() == null || m.getFileUrl().isBlank()) continue;
                LeaveMaterial mat = new LeaveMaterial();
                mat.setApplicationId(app.getId());
                // 未知材料类型统一落 OTHER，避免把前端传来的脏值写进库
                mat.setMaterialType(MATERIAL_TYPES.contains(m.getMaterialType())
                        ? m.getMaterialType() : "OTHER");
                mat.setFileName(m.getFileName());
                mat.setFileUrl(m.getFileUrl());
                mat.setFileSize(m.getFileSize());
                mat.setMimeType(m.getMimeType());
                mat.setUploadedBy(CurrentUser.requireUserId());
                mat.setCreatedAt(now);
                materialMapper.insert(mat);
            }
        }

        writeLog(app.getId(), null, "SUBMIT", null, "PENDING", "提交申请");
        log.info("application submitted: {} by student {}", app.getApplicationNo(), sp.getId());

        // #15 提交即通知审批辅导员（没有辅导员则通知管理员待办池）
        notifyApprover(app, "APPLICATION_SUBMITTED", "有新的请假申请待审批",
                "学号 " + sp.getStudentNo() + " 提交了" + (retroactive ? "事后补假" : "请假")
                        + "申请（" + req.getReason().trim() + "），请及时审批");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", app.getId());
        data.put("applicationNo", app.getApplicationNo());
        data.put("status", "PENDING");
        return data;
    }

    /** 通知审批辅导员；无辅导员（管理员池/历史数据查不到）时通知所有在职管理员 */
    private void notifyApprover(LeaveApplication app, String type, String title, String content) {
        Long approver = app.getApproverTeacherId();
        if (approver == null && app.getStudentId() != null) {
            StudentProfile sp = studentMapper.selectById(app.getStudentId());
            if (sp != null) {
                TeacherClass tc = teacherClassMapper.selectOne(
                        Wrappers.<TeacherClass>lambdaQuery().eq(TeacherClass::getClassId, sp.getClassId()));
                if (tc != null) {
                    TeacherProfile tp = teacherProfileMapper.selectById(tc.getTeacherId());
                    if (tp != null) approver = tp.getUserId();
                }
            }
        }
        if (approver != null) {
            notificationService.notifyUser(approver, type, title, content, app.getId());
            return;
        }
        List<User> admins = userMapper.selectList(Wrappers.<User>lambdaQuery()
                .eq(User::getRole, "ADMIN").eq(User::getStatus, "ACTIVE"));
        for (User a : admins) {
            notificationService.notifyUser(a.getId(), type, title, content, app.getId());
        }
    }

    /**
     * 生成申请编号并插入。
     *
     * <p>编号规则：{@code LA + yyyyMMdd + 4 位当日序号}。序号由
     * {@code daily_application_seq} 原子递增（{@code LAST_INSERT_ID(next_val+1)}），
     * 并发提交各自拿到不同号；仍兜底重试以跳过演示种子等固定编号的占用。
     * 旧实现用 {@code count(*) + 1 + i} 重试 5 次，≥6 人同刻提交靠后者会直接 500（V1.8 修）。
     */
    private void insertWithRetryNo(LeaveApplication app) {
        LocalDate day = LocalDate.now();
        String dayStr = day.toString().replace("-", "");
        for (int i = 0; i < 20; i++) {
            dailySeqMapper.bump(day);
            Long seq = dailySeqMapper.lastValue();
            String no = String.format("LA%s%04d", dayStr, seq == null ? 1 : seq);
            app.setApplicationNo(no);
            try {
                applicationMapper.insert(app);
                return;
            } catch (DuplicateKeyException e) {
                app.setId(null);
                log.warn("application_no collision, retry: {}", no);
            }
        }
        throw new BizException(ErrorCode.INTERNAL_ERROR, "生成申请编号失败，请重试");
    }

    /** 材料/佐证归属校验：路径格式合法且登记为当前用户上传 */
    private boolean ownsFile(String url, Long uploaderUserId) {
        if (url == null || uploaderUserId == null
                || !FILE_URL_PATTERN.matcher(url).matches()) {
            return false;
        }
        Long n = uploadedFileMapper.selectCount(Wrappers.<UploadedFile>lambdaQuery()
                .eq(UploadedFile::getUserId, uploaderUserId)
                .eq(UploadedFile::getFileUrl, url));
        return n != null && n > 0;
    }

    // ==================== 学生档案：紧急联系人 ====================

    /**
     * 学生自己维护紧急联系人（家长换号时要能改）。
     *
     * <p><b>为什么是学生端而不是教师端</b>：紧急联系人属于学生档案，
     * 教师的数据边界是"负责班级的请假数据"，不应能改学生档案。
     * 管理员只在开户时录初始值（来自入学登记），之后由学生自己维护，教师只读。
     */
    @Transactional
    public void updateEmergencyContact(String contact, String phone) {
        StudentProfile sp = queryService.currentStudent();
        String c = contact == null ? null : contact.trim();
        String p = phone == null ? null : phone.trim();
        if (c != null && c.length() > 50) {
            throw new BizException(ErrorCode.BAD_PARAM, "紧急联系人姓名不能超过 50 字");
        }
        if (p != null && !p.isEmpty() && !p.matches("^1[3-9]\\d{9}$")) {
            throw new BizException(ErrorCode.BAD_PARAM, "紧急联系人手机号格式不正确");
        }
        studentMapper.update(null, Wrappers.<StudentProfile>lambdaUpdate()
                .set(StudentProfile::getEmergencyContact, c == null || c.isEmpty() ? null : c)
                .set(StudentProfile::getEmergencyPhone, p == null || p.isEmpty() ? null : p)
                .set(StudentProfile::getUpdatedAt, LocalDateTime.now())
                .eq(StudentProfile::getId, sp.getId()));
    }

    // ==================== 5.5 撤回 ====================

    @Transactional
    public void withdraw(Long applicationId, String reason) {
        LeaveApplication app = loadOwned(applicationId);
        if (!"PENDING".equals(app.getStatus())) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有待审批的申请可以撤回");
        }
        // 条件更新：只有状态仍是 PENDING 才改，防并发
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "WITHDRAWN")
                        .set(LeaveApplication::getUpdatedAt, LocalDateTime.now())
                        .eq(LeaveApplication::getId, applicationId)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT);
        }
        // 撤回原因写日志（主表没有 withdraw_reason 字段，03 §5.5 R-11）
        writeLog(applicationId, null, "WITHDRAW", "PENDING", "WITHDRAWN",
                reason == null || reason.isBlank() ? "本人撤回" : reason);
    }

    // ==================== 5.6 取消 ====================

    @Transactional
    public void cancel(Long applicationId, String reason) {
        LeaveApplication app = loadOwned(applicationId);
        EffectiveStatus es = EffectiveStatus.of(app, LocalDateTime.now());
        if (!"APPROVED".equals(app.getStatus()) || es != EffectiveStatus.WAITING_START) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有尚未开始的已通过申请可以取消");
        }

        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "CANCELLED")
                        .set(LeaveApplication::getCancelReason, reason)
                        .set(LeaveApplication::getCancelledAt, LocalDateTime.now())
                        .set(LeaveApplication::getCancelledByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getUpdatedAt, LocalDateTime.now())
                        .eq(LeaveApplication::getId, applicationId)
                        .eq(LeaveApplication::getStatus, "APPROVED"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT);
        }

        // 取消时若还有待审续假，一并撤回（03 §5.6）
        autoWithdrawPendingExtension(applicationId, "CANCELLED", "原申请已取消，续假自动撤回");
        writeLog(applicationId, null, "CANCEL", "APPROVED", "CANCELLED",
                reason == null || reason.isBlank() ? "本人取消" : reason);
        // 必须告诉辅导员：他已经批过假，学生又取消了。不通知的话老师会按"该生在外"
        // 去点名/查寝，这是实打实的业务事故。
        notifyCounselorCancelled(app);
    }

    /**
     * 学生取消已批准申请后，通知其班级辅导员（站内消息）。
     *
     * <p>链路：student → student_profile.class_id → teacher_class → teacher_profile → user.id。
     * 任何一环缺失都直接返回 —— 取消本身已经成功，通知失败不能回滚主流程。
     */
    private void notifyCounselorCancelled(LeaveApplication app) {
        try {
            StudentProfile sp = studentMapper.selectById(app.getStudentId());
            if (sp == null) return;
            TeacherClass tc = teacherClassMapper.selectOne(
                    Wrappers.<TeacherClass>lambdaQuery().eq(TeacherClass::getClassId, sp.getClassId()));
            if (tc == null) return;
            TeacherProfile tp = teacherProfileMapper.selectById(tc.getTeacherId());
            if (tp == null || tp.getUserId() == null) return;

            User stu = userMapper.selectById(sp.getUserId());
            String who = stu == null ? "学生" : stu.getRealName();
            String when = app.getStartTime().toString().replace('T', ' ');
            notificationService.notifyUser(tp.getUserId(), "APPLICATION_CANCELLED",
                    "学生取消了已批准的请假",
                    who + " 取消了 " + when + " 的请假（已通过审批），点名与查寝请留意。",
                    app.getId());
        } catch (Exception e) {
            log.warn("notify counselor failed: appId={} err={}", app.getId(), e.getMessage());
        }
    }

    // ==================== 5.7 校内确认结束 ====================

    /**
     * 校内确认结束（03 §5.7）。
     *
     * <p>不加 @Transactional：事务边界在 {@link CheckinCompletionService#complete}，
     * 这样"完成"与"失败记录"两条路径各自有正确的事务语义。
     */
    public Map<String, Object> checkinOnCampus(Long applicationId) {
        LeaveApplication app = loadOwned(applicationId);
        if (!"ON_CAMPUS".equals(app.getLeaveScene())) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "校内请假才能用自主确认");
        }
        return completionService.complete(app, "ON_CAMPUS_CONFIRM", null);
    }

    // ==================== 5.8 GPS 销假 ====================

    /**
     * 离校返校 GPS 销假（03 §5.8）。
     *
     * <p>距离用 Haversine 实时算（不信任前端传的"是否在校区内"）。
     *
     * <p><b>不加 @Transactional</b>：通过走事务，不通过只写一条失败记录（必须保留）。
     * 之前这个方法整体加了事务，导致超距时失败记录被回滚，学生随后申请人工核验
     * 会报「没有定位失败记录」—— 这是个真 bug，已修复。
     */
    public Map<String, Object> checkinGps(Long applicationId, Double latitude, Double longitude, Double accuracy) {
        LeaveApplication app = loadOwned(applicationId);
        if (!"OFF_CAMPUS".equals(app.getLeaveScene())) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "离校请假才能用定位销假");
        }
        if (latitude == null || longitude == null || !GeoUtil.isValid(latitude, longitude)) {
            throw new BizException(ErrorCode.BAD_PARAM, "定位坐标无效，请重新定位");
        }
        // 定位精度容差（V1.8）：精度太差（> CHECKIN_MAX_ACCURACY_M，默认 100m）不允许拿来做销假判定
        int maxAccuracy = intConfig("CHECKIN_MAX_ACCURACY_M", 100);
        if (accuracy != null && (accuracy <= 0 || accuracy > maxAccuracy)) {
            throw new BizException(ErrorCode.BAD_PARAM,
                    "定位精度不足（±" + Math.round(accuracy) + " 米，要求 ≤ " + maxAccuracy + " 米），请到开阔处重试");
        }

        double centerLat = doubleConfig("CAMPUS_CENTER_LAT", 30.0);
        double centerLng = doubleConfig("CAMPUS_CENTER_LNG", 120.0);
        int radius = intConfig("OFF_CAMPUS_CHECK_RADIUS_M", 100);

        double distance = GeoUtil.distanceMeters(latitude, longitude, centerLat, centerLng);
        BigDecimal distanceM = BigDecimal.valueOf(distance).setScale(2, RoundingMode.HALF_UP);

        if (distance <= radius) {
            Map<String, Object> data = completionService.complete(app, "GPS", distanceM);
            data.put("passed", true);
            data.put("distanceM", distanceM);
            return data;
        }

        // 未通过：记录一条 GPS FAILED（事务外，必须保留），主状态不变
        completionService.recordGpsFailure(applicationId, distanceM);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("passed", false);
        detail.put("distanceM", distanceM);
        detail.put("allowedRadiusM", radius);
        detail.put("options", List.of("RETRY", "MANUAL_REVIEW"));
        throw new BizException(ErrorCode.LOCATION_OUT_OF_RANGE,
                "定位距离超出允许范围（距校区 " + Math.round(distance) + " 米）", detail);
    }

    // ==================== 5.9 申请人工核验 ====================

    /**
     * 定位失败后申请人工核验。
     *
     * <p>按 D-01 决策：<b>新建一条 MANUAL_REVIEW 记录</b>，不改写原 GPS 记录。
     * 这样"驳回后再次申请"天然成立，历史也可追溯。
     */
    @Transactional
    public Map<String, Object> applyManualReview(Long applicationId, String reason, String evidenceUrl) {
        loadOwned(applicationId);

        // 锁申请行：同一申请并发点两次「申请人工核验」时串行化，否则两个请求
        // 都能通过下面的 PENDING count 检查、各插一条 PENDING_REVIEW 待办。
        // 锁序与审批链一致：先锁 leave_application。
        LeaveApplication app = applicationMapper.selectOne(
                Wrappers.<LeaveApplication>lambdaQuery()
                        .eq(LeaveApplication::getId, applicationId)
                        .last("FOR UPDATE"));
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND);

        // 状态门禁：只有请假中 / 逾期的申请才需要核验销假。
        // 以前不校验 —— 待审批、已完成、已撤回的申请都能挂核验待办。
        EffectiveStatus es = EffectiveStatus.of(app, LocalDateTime.now());
        if (es != EffectiveStatus.IN_PROGRESS && es != EffectiveStatus.OVERDUE) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有请假中或逾期的申请可以申请人工核验");
        }

        // 返校佐证（可选）：必须是本人上传的 /files/yyyy/MM/uuid.ext（V1.8 归属校验）
        if (evidenceUrl != null) {
            evidenceUrl = evidenceUrl.trim();
            if (evidenceUrl.isEmpty()) {
                evidenceUrl = null;
            } else if (evidenceUrl.length() > 500
                    || !ownsFile(evidenceUrl, CurrentUser.requireUserId())) {
                throw new BizException(ErrorCode.BAD_PARAM, "佐证材料无效或不属于当前账号，请重新上传");
            }
        }

        // 前置：存在 GPS FAILED 记录
        Long failedCount = checkinLogMapper.selectCount(
                Wrappers.<LeaveCheckinLog>lambdaQuery()
                        .eq(LeaveCheckinLog::getApplicationId, applicationId)
                        .eq(LeaveCheckinLog::getCheckType, "GPS")
                        .eq(LeaveCheckinLog::getCheckResult, "FAILED"));
        if (failedCount == null || failedCount == 0) {
            throw new BizException(ErrorCode.CHECKIN_NOT_PROCESSABLE, "没有定位失败记录，无法申请人工核验");
        }

        // 前置：当前没有待核验记录
        Long pendingCount = checkinLogMapper.selectCount(
                Wrappers.<LeaveCheckinLog>lambdaQuery()
                        .eq(LeaveCheckinLog::getApplicationId, applicationId)
                        .eq(LeaveCheckinLog::getReviewStatus, "PENDING_REVIEW"));
        if (pendingCount != null && pendingCount > 0) {
            throw new BizException(ErrorCode.CHECKIN_NOT_PROCESSABLE, "已有一条待核验记录，请等待辅导员处理");
        }

        // 取最近一条 GPS 距离，带到核验记录上（辅导员可看到"距校区 320 米"）
        LeaveCheckinLog lastGps = checkinLogMapper.selectOne(
                Wrappers.<LeaveCheckinLog>lambdaQuery()
                        .eq(LeaveCheckinLog::getApplicationId, applicationId)
                        .eq(LeaveCheckinLog::getCheckType, "GPS")
                        .orderByDesc(LeaveCheckinLog::getCheckTime)
                        .last("LIMIT 1"));

        LeaveCheckinLog logRow = new LeaveCheckinLog();
        logRow.setApplicationId(applicationId);
        logRow.setCheckType("MANUAL_REVIEW");
        logRow.setCheckResult("FAILED");
        logRow.setReviewStatus("PENDING_REVIEW");
        logRow.setDistanceM(lastGps == null ? null : lastGps.getDistanceM());
        logRow.setEvidenceUrl(evidenceUrl);
        logRow.setOperatorId(CurrentUser.requireUserId());
        logRow.setCheckTime(LocalDateTime.now());
        logRow.setCreatedAt(LocalDateTime.now());
        checkinLogMapper.insert(logRow);

        writeLog(applicationId, null, "MANUAL_REVIEW", null, null,
                reason == null || reason.isBlank() ? "申请人工核验" : reason);
        notifyApprover(app, "CHECKIN_SUBMITTED", "有新的销假人工核验待处理",
                "学生已提交返校销假人工核验，请及时处理");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("checkinLogId", logRow.getId());
        data.put("reviewStatus", "PENDING_REVIEW");
        return data;
    }

    // ==================== 5.10 申请续假 ====================

    @Transactional
    public Map<String, Object> applyExtension(Long applicationId, String requestedEndTime, String reason) {
        LeaveApplication app = loadOwned(applicationId);
        LocalDateTime now = LocalDateTime.now();
        EffectiveStatus es = EffectiveStatus.of(app, now);
        if (es != EffectiveStatus.IN_PROGRESS && es != EffectiveStatus.OVERDUE) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有请假中或逾期的申请可以续假");
        }

        LocalDateTime newEnd = parseTime(requestedEndTime);
        LocalDateTime baseline = app.getEndTime().isAfter(now) ? app.getEndTime() : now;
        if (!newEnd.isAfter(baseline)) {
            throw new BizException(ErrorCode.TIME_INVALID, "续假后的结束时间必须晚于原结束时间");
        }
        // #14 续假时长封顶（默认 7 天），超过走线下学院审批
        int maxDays = intConfig("MAX_LEAVE_DAYS", 7);
        if (java.time.Duration.between(baseline, newEnd).compareTo(java.time.Duration.ofDays(maxDays)) > 0) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED,
                    "续假最长 " + maxDays + " 天：超过需线下学院审批");
        }

        // 同一申请不能有第二条待审续假（DB 生成列唯一键兜底，这里先给友好提示）
        Long pending = extensionMapper.selectCount(
                Wrappers.<LeaveExtension>lambdaQuery()
                        .eq(LeaveExtension::getApplicationId, applicationId)
                        .eq(LeaveExtension::getStatus, "PENDING"));
        if (pending != null && pending > 0) {
            throw new BizException(ErrorCode.EXTENSION_EXISTS);
        }

        // 与本人其他有效申请不重叠（续假相当于把区间往后延，要检查冲突）
        Long overlap = applicationMapper.selectCount(
                Wrappers.<LeaveApplication>lambdaQuery()
                        .eq(LeaveApplication::getStudentId, app.getStudentId())
                        .ne(LeaveApplication::getId, applicationId)
                        .in(LeaveApplication::getStatus, List.of("PENDING", "APPROVED"))
                        .lt(LeaveApplication::getStartTime, newEnd)
                        .gt(LeaveApplication::getEndTime, app.getStartTime()));
        if (overlap != null && overlap > 0) {
            throw new BizException(ErrorCode.TIME_OVERLAP, "续假后会与另一条申请时间重叠");
        }

        LeaveExtension ext = new LeaveExtension();
        ext.setApplicationId(applicationId);
        ext.setRequestedEndTime(newEnd);
        ext.setReason(reason == null ? "续假申请" : reason);
        ext.setStatus("PENDING");
        ext.setCreatedAt(now);
        ext.setUpdatedAt(now);
        try {
            extensionMapper.insert(ext);
        } catch (DuplicateKeyException e) {
            // 生成列唯一键命中：并发下第二条待审续假
            throw new BizException(ErrorCode.EXTENSION_EXISTS);
        }

        writeLog(applicationId, ext.getId(), "EXTENSION_SUBMIT", null, null,
                "申请续假至 " + newEnd.format(DT));
        notifyApprover(app, "EXTENSION_SUBMITTED", "有新的续假申请待审批",
                "学生申请将请假延长至 " + newEnd.format(DT) + "，请及时审批");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", ext.getId());
        data.put("status", "PENDING");
        return data;
    }

    // ==================== 5.11 撤回续假 ====================

    @Transactional
    public void withdrawExtension(Long extensionId, String reason) {
        LeaveExtension ext = extensionMapper.selectById(extensionId);
        if (ext == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        loadOwned(ext.getApplicationId());   // 越权防护

        if (!"PENDING".equals(ext.getStatus())) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有待审批的续假可以撤回");
        }
        int rows = extensionMapper.update(null,
                Wrappers.<LeaveExtension>lambdaUpdate()
                        .set(LeaveExtension::getStatus, "WITHDRAWN")
                        .set(LeaveExtension::getWithdrawReason, reason)
                        .set(LeaveExtension::getWithdrawnAt, LocalDateTime.now())
                        .set(LeaveExtension::getWithdrawnBy, CurrentUser.requireUserId())
                        .set(LeaveExtension::getUpdatedAt, LocalDateTime.now())
                        .eq(LeaveExtension::getId, extensionId)
                        .eq(LeaveExtension::getStatus, "PENDING"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT);
        }
        writeLog(ext.getApplicationId(), extensionId, "EXTENSION_WITHDRAW", null, null,
                reason == null || reason.isBlank() ? "本人撤回续假" : reason);
    }

    /** 自动撤回该申请下所有 PENDING 续假，返回受影响条数 */
    private int autoWithdrawPendingExtension(Long applicationId, String reasonCode, String reason) {
        return extensionMapper.update(null,
                Wrappers.<LeaveExtension>lambdaUpdate()
                        .set(LeaveExtension::getStatus, "WITHDRAWN")
                        .set(LeaveExtension::getWithdrawReason, reason)
                        .set(LeaveExtension::getWithdrawnAt, LocalDateTime.now())
                        .set(LeaveExtension::getUpdatedAt, LocalDateTime.now())
                        .eq(LeaveExtension::getApplicationId, applicationId)
                        .eq(LeaveExtension::getStatus, "PENDING"));
    }

    // ==================== 工具 ====================

    /** 取申请并校验归属：学生只能操作自己的 */
    private LeaveApplication loadOwned(Long applicationId) {
        StudentProfile sp = queryService.currentStudent();
        LeaveApplication app = applicationMapper.selectById(applicationId);
        if (app == null || !Objects.equals(app.getStudentId(), sp.getId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return app;
    }

    private LocalDateTime parseTime(String s) {
        try {
            return LocalDateTime.parse(s.trim(), DT);
        } catch (DateTimeParseException e) {
            throw new BizException(ErrorCode.TIME_INVALID, "时间格式应为 yyyy-MM-dd HH:mm:ss");
        }
    }

    private void writeLog(Long applicationId, Long extensionId, String action,
                          String oldStatus, String newStatus, String comment) {
        LeaveApprovalLog logRow = new LeaveApprovalLog();
        logRow.setApplicationId(applicationId);
        logRow.setExtensionId(extensionId);
        logRow.setOperatorId(CurrentUser.requireUserId());
        logRow.setAction(action);
        logRow.setOldStatus(oldStatus);
        logRow.setNewStatus(newStatus);
        logRow.setComment(comment);
        logRow.setCreatedAt(LocalDateTime.now());
        approvalLogMapper.insert(logRow);
    }

    private double doubleConfig(String key, double def) {
        SystemConfig c = configMapper.selectOne(
                Wrappers.<SystemConfig>lambdaQuery().eq(SystemConfig::getConfigKey, key));
        if (c == null || c.getConfigValue() == null) return def;
        try {
            return Double.parseDouble(c.getConfigValue());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private int intConfig(String key, int def) {
        return (int) doubleConfig(key, def);
    }
}
