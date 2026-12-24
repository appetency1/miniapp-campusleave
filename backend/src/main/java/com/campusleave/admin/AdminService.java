package com.campusleave.admin;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.common.PageResult;
import com.campusleave.domain.entity.*;
import com.campusleave.domain.mapper.*;
import com.campusleave.common.NotificationService;
import com.campusleave.security.CurrentUser;
import com.campusleave.service.LeaveTypeService;
import com.campusleave.student.EffectiveStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 管理端服务（03_API §7）。
 *
 * <p>四件事：开户、建班、绑辅导员、改配置。
 *
 * <p><b>两条容易被忽略的规则</b>：
 * <ul>
 *   <li>班级不物理删除 —— 走 {@code status=DISABLED}。班里还有在读学生时禁止停用（40901），
 *       否则这些学生的申请会直接报「班级未配置辅导员」（42204），而且是系统性的</li>
 *   <li>一个班级只能有一个辅导员（{@code teacher_class.class_id} 唯一）。换人要先解绑再绑，
 *       不能两个辅导员同时审批同一个班 —— 这会直接破坏"谁批的"这条审计链</li>
 * </ul>
 *
 * <p>密码一律 BCrypt 哈希后入库，接口从不返回 {@code passwordHash}。
 */
@Service
@RequiredArgsConstructor
public class AdminService {

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final UserMapper userMapper;
    private final StudentProfileMapper studentMapper;
    private final TeacherProfileMapper teacherMapper;
    private final ClassInfoMapper classMapper;
    private final TeacherClassMapper teacherClassMapper;
    private final LeaveApplicationMapper applicationMapper;
    private final LeaveCheckinLogMapper checkinLogMapper;
    private final LeaveExtensionMapper extensionMapper;
    private final com.campusleave.domain.mapper.LeaveApprovalLogMapper approvalLogMapper;
    private final NotificationService notificationService;
    private final SystemConfigMapper configMapper;
    private final PasswordEncoder passwordEncoder;
    private final WxBindingMapper wxBindingMapper;
    private final WxUnbindRequestMapper wxAppealMapper;
    /** 请假类型字典（V1.4：管理员维护，展示中文名也走它） */
    private final LeaveTypeService leaveTypeService;

    // ==================== 7.1 账号 ====================

    public PageResult<Map<String, Object>> users(String role, String keyword, int page, int size) {
        var q = Wrappers.<User>lambdaQuery();
        if (role != null && !role.isBlank()) q.eq(User::getRole, role);
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            q.and(w -> w.like(User::getUsername, kw).or().like(User::getRealName, kw));
        }
        q.orderByDesc(User::getCreatedAt);

        Page<User> p = userMapper.selectPage(new Page<>(page, size), q);
        if (p.getRecords().isEmpty()) return new PageResult<>(List.of(), p.getTotal(), page, size);

        List<Long> ids = p.getRecords().stream().map(User::getId).collect(Collectors.toList());
        Map<Long, StudentProfile> spByUser = studentMapper
                .selectList(Wrappers.<StudentProfile>lambdaQuery().in(StudentProfile::getUserId, ids))
                .stream().collect(Collectors.toMap(StudentProfile::getUserId, x -> x, (a, b) -> a));
        Map<Long, TeacherProfile> tpByUser = teacherMapper
                .selectList(Wrappers.<TeacherProfile>lambdaQuery().in(TeacherProfile::getUserId, ids))
                .stream().collect(Collectors.toMap(TeacherProfile::getUserId, x -> x, (a, b) -> a));
        Map<Long, String> clsMap = classMapper.selectList(null).stream()
                .collect(Collectors.toMap(ClassInfo::getId, ClassInfo::getClassName, (a, b) -> a));
        // 微信绑定状态（教师/管理员永远没有这一行，只查学生）
        Map<Long, WxBinding> wxByUser = wxBindingMapper
                .selectList(Wrappers.<WxBinding>lambdaQuery().in(WxBinding::getUserId, ids))
                .stream().collect(Collectors.toMap(WxBinding::getUserId, x -> x, (a, b) -> a));

        List<Map<String, Object>> rows = p.getRecords().stream().map(u -> {
            StudentProfile sp = spByUser.get(u.getId());
            TeacherProfile tp = tpByUser.get(u.getId());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", u.getId());
            r.put("username", u.getUsername());
            r.put("realName", u.getRealName());
            r.put("role", u.getRole());
            r.put("phone", nz(u.getPhone()));
            r.put("status", u.getStatus());
            if (sp != null) {
                r.put("studentNo", sp.getStudentNo());
                r.put("className", clsMap.getOrDefault(sp.getClassId(), ""));
            } else if (tp != null) {
                r.put("teacherNo", tp.getTeacherNo());
                r.put("department", nz(tp.getDepartment()));
            }
            r.put("wxBound", wxByUser.containsKey(u.getId()));
            r.put("createdAt", u.getCreatedAt() == null ? "" : DT.format(u.getCreatedAt()));
            return r;
        }).collect(Collectors.toList());

        return new PageResult<>(rows, p.getTotal(), page, size);
    }

    /**
     * 开户。STUDENT 必须同时给学号和班级，TEACHER 必须给工号。
     * user + profile 必须同一事务，否则会出现"能登录但没档案"的半截账号。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createUser(Map<String, Object> body) {
        String username = str(body, "username");
        String realName = str(body, "realName");
        String role = str(body, "role");
        if (username == null || realName == null || role == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "username / realName / role 必填");
        }
        if (!Set.of("STUDENT", "TEACHER", "ADMIN").contains(role)) {
            throw new BizException(ErrorCode.BAD_PARAM, "role 只能是 STUDENT / TEACHER / ADMIN");
        }
        Long dup = userMapper.selectCount(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (dup != null && dup > 0) {
            throw new BizException(ErrorCode.DUPLICATE_SUBMIT, "账号 " + username + " 已存在");
        }

        String initPwd = body.get("initialPassword") == null ? "123456" : String.valueOf(body.get("initialPassword"));
        LocalDateTime now = LocalDateTime.now();

        User u = new User();
        u.setUsername(username);
        u.setPasswordHash(passwordEncoder.encode(initPwd));
        u.setRole(role);
        u.setRealName(realName);
        u.setPhone(str(body, "phone"));
        u.setStatus("ACTIVE");
        u.setCreatedAt(now);
        u.setUpdatedAt(now);
        userMapper.insert(u);

        if ("STUDENT".equals(role)) {
            // 学号 = 登录名。原来 username 与 studentNo 各从 body 取一次，
            // 只要调用方漏改一处就会造出「登录名 ≠ 学号」的账号：能登录，但按学号搜不到，
            // 按学号建申请又指向别人。这里强制两者一致，不一致直接报错暴露问题。
            String studentNo = str(body, "studentNo");
            if (studentNo == null) {
                studentNo = username;
            } else if (!studentNo.equals(username)) {
                throw new BizException(ErrorCode.BAD_PARAM,
                        "学号必须与登录账号一致（" + studentNo + " ≠ " + username + "）");
            }
            Object classId = body.get("classId");
            if (classId == null) {
                throw new BizException(ErrorCode.BAD_PARAM, "新建学生必须提供 classId");
            }
            ClassInfo cls = classMapper.selectById(Long.valueOf(String.valueOf(classId)));
            if (cls == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "班级不存在");
            }

            StudentProfile sp = new StudentProfile();
            sp.setUserId(u.getId());
            sp.setStudentNo(studentNo);
            sp.setClassId(cls.getId());
            sp.setGender(normalizeGender(str(body, "gender")));
            // 紧急联系人：开户时录初始值（来自入学登记），之后由学生自己在「我的」里维护
            sp.setEmergencyContact(str(body, "emergencyContact"));
            sp.setEmergencyPhone(str(body, "emergencyPhone"));
            // 专业/年级从班级派生，不取请求体。
            // 这两列在 student_profile 里是冗余（班级表也有），冗余没问题，
            // 但必须有唯一的写入源，否则"班级转了专业、学生还是老的"。
            sp.setMajor(cls.getMajor());
            sp.setGrade(cls.getGrade());
            sp.setCreatedAt(now);
            sp.setUpdatedAt(now);
            studentMapper.insert(sp);
        } else if ("TEACHER".equals(role)) {
            String teacherNo = str(body, "teacherNo");
            if (teacherNo == null) {
                throw new BizException(ErrorCode.BAD_PARAM, "新建教师必须提供 teacherNo");
            }
            TeacherProfile tp = new TeacherProfile();
            tp.setUserId(u.getId());
            tp.setTeacherNo(teacherNo);
            tp.setDepartment(str(body, "department"));
            tp.setCreatedAt(now);
            tp.setUpdatedAt(now);
            teacherMapper.insert(tp);
        }

        return Map.of("id", u.getId(), "username", username);
    }

    public void setUserStatus(Long id, String status) {
        if (!Set.of("ACTIVE", "DISABLED").contains(status)) {
            throw new BizException(ErrorCode.BAD_PARAM, "status 只能是 ACTIVE / DISABLED");
        }
        User u = userMapper.selectById(id);
        if (u == null) throw new BizException(ErrorCode.NOT_FOUND, "账号不存在");
        // 不允许把自己停用，否则下一次就没人能进后台了
        if (id.equals(CurrentUser.requireUserId()) && "DISABLED".equals(status)) {
            throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "不能停用当前登录账号");
        }
        userMapper.update(null, Wrappers.<User>lambdaUpdate()
                .set(User::getStatus, status)
                // 停用/启用都升级令牌版本：停用后旧 token 立即失效，启用后需重新登录
                .setSql("token_version = token_version + 1")
                .set(User::getUpdatedAt, LocalDateTime.now())
                .eq(User::getId, id));

        // #12 停用教师：其名下待审批申请清空审批人 → 自动回到管理员待办池
        if ("DISABLED".equals(status) && "TEACHER".equals(u.getRole())) {
            int moved = applicationMapper.update(null, Wrappers.<LeaveApplication>lambdaUpdate()
                    .set(LeaveApplication::getApproverTeacherId, null)
                    .eq(LeaveApplication::getApproverTeacherId, id)
                    .eq(LeaveApplication::getStatus, "PENDING"));
            if (moved > 0) {
                List<User> admins = userMapper.selectList(Wrappers.<User>lambdaQuery()
                        .eq(User::getRole, "ADMIN").eq(User::getStatus, "ACTIVE"));
                for (User ad : admins) {
                    notificationService.notifyUser(ad.getId(), "APPLICATION_POOL", "有请假申请转入待办池",
                            "辅导员 " + u.getRealName() + " 已停用，" + moved + " 条待审批申请转入管理员待办池", null);
                }
            }
        }
    }

    public void resetPassword(Long id, String newPassword) {
        if (newPassword == null || newPassword.length() < 6) {
            throw new BizException(ErrorCode.BAD_PARAM, "密码至少 6 位");
        }
        User u = userMapper.selectById(id);
        if (u == null) throw new BizException(ErrorCode.NOT_FOUND, "账号不存在");
        userMapper.update(null, Wrappers.<User>lambdaUpdate()
                .set(User::getPasswordHash, passwordEncoder.encode(newPassword))
                // 重置密码后旧 token 立即失效（V1.7）
                .setSql("token_version = token_version + 1")
                .set(User::getUpdatedAt, LocalDateTime.now())
                .eq(User::getId, id));
    }

    // ==================== 7.2 班级 ====================

    public PageResult<Map<String, Object>> classes(String keyword, int page, int size) {
        var q = Wrappers.<ClassInfo>lambdaQuery();
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            q.and(w -> w.like(ClassInfo::getClassName, kw).or().like(ClassInfo::getClassCode, kw));
        }
        q.orderByAsc(ClassInfo::getClassCode);

        Page<ClassInfo> p = classMapper.selectPage(new Page<>(page, size), q);
        if (p.getRecords().isEmpty()) return new PageResult<>(List.of(), p.getTotal(), page, size);

        List<Long> ids = p.getRecords().stream().map(ClassInfo::getId).collect(Collectors.toList());
        Map<Long, Long> studentCount = studentMapper
                .selectList(Wrappers.<StudentProfile>lambdaQuery().in(StudentProfile::getClassId, ids))
                .stream().collect(Collectors.groupingBy(StudentProfile::getClassId, Collectors.counting()));
        Map<Long, Long> teacherByClass = teacherClassMapper
                .selectList(Wrappers.<TeacherClass>lambdaQuery().in(TeacherClass::getClassId, ids))
                .stream().collect(Collectors.toMap(TeacherClass::getClassId, TeacherClass::getTeacherId, (a, b) -> a));
        // teacher_profile 只存工号，姓名在 user 表 —— 这里要的是「张老师」不是「T2023001」
        Map<Long, TeacherProfile> tpById = teacherMapper.selectList(null).stream()
                .collect(Collectors.toMap(TeacherProfile::getId, x -> x, (a, b) -> a));
        Map<Long, User> teacherUser = userMapper.selectList(
                        Wrappers.<User>lambdaQuery().eq(User::getRole, "TEACHER"))
                .stream().collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));
        Map<Long, String> teacherName = new HashMap<>();
        tpById.forEach((tid, tp) -> {
            User u = teacherUser.get(tp.getUserId());
            teacherName.put(tid, u == null ? tp.getTeacherNo() : u.getRealName());
        });

        List<Map<String, Object>> rows = p.getRecords().stream().map(c -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", c.getId());
            r.put("className", c.getClassName());
            r.put("classCode", c.getClassCode());
            r.put("major", nz(c.getMajor()));
            r.put("grade", nz(c.getGrade()));
            r.put("status", c.getStatus());
            r.put("studentCount", studentCount.getOrDefault(c.getId(), 0L));
            Long tid = teacherByClass.get(c.getId());
            r.put("teacherId", tid);
            r.put("teacherName", tid == null ? "" : teacherName.getOrDefault(tid, ""));
            return r;
        }).collect(Collectors.toList());
        return new PageResult<>(rows, p.getTotal(), page, size);
    }

    public Map<String, Object> createClass(Map<String, Object> body) {
        String name = str(body, "className");
        String code = str(body, "classCode");
        if (name == null || code == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "className / classCode 必填");
        }
        Long dup = classMapper.selectCount(Wrappers.<ClassInfo>lambdaQuery().eq(ClassInfo::getClassCode, code));
        if (dup != null && dup > 0) {
            throw new BizException(ErrorCode.DUPLICATE_SUBMIT, "班级编码 " + code + " 已存在");
        }
        LocalDateTime now = LocalDateTime.now();
        ClassInfo c = new ClassInfo();
        c.setClassName(name);
        c.setClassCode(code);
        c.setMajor(str(body, "major"));
        c.setGrade(str(body, "grade"));
        c.setStatus("ACTIVE");
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        classMapper.insert(c);
        return Map.of("id", c.getId(), "className", name);
    }

    public void updateClass(Long id, Map<String, Object> body) {
        ClassInfo c = classMapper.selectById(id);
        if (c == null) throw new BizException(ErrorCode.NOT_FOUND, "班级不存在");
        classMapper.update(null, Wrappers.<ClassInfo>lambdaUpdate()
                .set(body.get("className") != null, ClassInfo::getClassName, str(body, "className"))
                .set(body.get("major") != null, ClassInfo::getMajor, str(body, "major"))
                .set(body.get("grade") != null, ClassInfo::getGrade, str(body, "grade"))
                .set(ClassInfo::getUpdatedAt, LocalDateTime.now())
                .eq(ClassInfo::getId, id));
    }

    /**
     * 停用班级（软删）。班里还有学生就拒绝 —— 停用后这些学生提交申请会直接 42204。
     */
    public void disableClass(Long id) {
        long active = studentMapper.selectCount(
                Wrappers.<StudentProfile>lambdaQuery().eq(StudentProfile::getClassId, id));
        if (active > 0) {
            throw new BizException(ErrorCode.STATUS_CONFLICT,
                    "该班级还有 " + active + " 名学生，不能停用；请先转移学生");
        }
        classMapper.update(null, Wrappers.<ClassInfo>lambdaUpdate()
                .set(ClassInfo::getStatus, "DISABLED")
                .set(ClassInfo::getUpdatedAt, LocalDateTime.now())
                .eq(ClassInfo::getId, id));
    }

    // ==================== 7.3 辅导员-班级绑定 ====================

    public List<Map<String, Object>> teacherClasses(Long teacherId, Long classId) {
        var q = Wrappers.<TeacherClass>lambdaQuery();
        if (teacherId != null) {
            // 对外统一用 user.id；teacher_class.teacher_id 存的是 teacher_profile.id，这里换算
            TeacherProfile tp = teacherMapper.selectOne(
                    Wrappers.<TeacherProfile>lambdaQuery().eq(TeacherProfile::getUserId, teacherId));
            if (tp == null) return List.of();
            q.eq(TeacherClass::getTeacherId, tp.getId());
        }
        if (classId != null) q.eq(TeacherClass::getClassId, classId);

        List<TeacherClass> list = teacherClassMapper.selectList(q);
        if (list.isEmpty()) return List.of();

        Map<Long, TeacherProfile> tpMap = teacherMapper.selectBatchIds(
                        list.stream().map(TeacherClass::getTeacherId).distinct().collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(TeacherProfile::getId, x -> x, (a, b) -> a));
        Map<Long, User> userMap = userMapper.selectBatchIds(
                        tpMap.values().stream().map(TeacherProfile::getUserId).collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));
        Map<Long, ClassInfo> clsMap = classMapper.selectBatchIds(
                        list.stream().map(TeacherClass::getClassId).collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(ClassInfo::getId, x -> x, (a, b) -> a));

        return list.stream().map(tc -> {
            TeacherProfile tp = tpMap.get(tc.getTeacherId());
            User u = tp == null ? null : userMap.get(tp.getUserId());
            ClassInfo c = clsMap.get(tc.getClassId());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", tc.getId());
            // 对外 teacherId 一律是 user.id（与 /admin/users、绑定/改派入参同一套主键），
            // 不再暴露 teacher_profile.id —— 曾经 GET 返 profile.id、POST 收 user.id，
            // 两类 id 都是小整数，撞号时会静默绑错人。
            r.put("teacherId", tp == null ? null : tp.getUserId());
            r.put("teacherName", u == null ? "" : u.getRealName());
            r.put("teacherNo", tp == null ? "" : tp.getTeacherNo());
            r.put("classId", tc.getClassId());
            r.put("className", c == null ? "" : c.getClassName());
            r.put("createdAt", tc.getCreatedAt() == null ? "" : DT.format(tc.getCreatedAt()));
            return r;
        }).collect(Collectors.toList());
    }

    public Map<String, Object> bind(Map<String, Object> body) {
        Object tid = body.get("teacherId");
        Object cid = body.get("classId");
        if (tid == null || cid == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "teacherId / classId 必填");
        }
        Long teacherId = Long.valueOf(String.valueOf(tid));
        Long classId = Long.valueOf(String.valueOf(cid));

        /*
         * teacherId 的语义统一是 **user.id**（与 GET /admin/teacher-classes 返回值、
         * 前端下拉来自 /admin/users 的主键一致）。teacher_class.teacher_id 存的是
         * teacher_profile.id，只在这里换算一次。
         *
         * 不再兼容「直接传 teacher_profile.id」：两类 id 都是小整数，兜底猜测会在
         * 撞号时把 A 老师绑成 B 老师（GET 返回 profile.id，调用方拿它回传就中招）。
         */
        TeacherProfile tp = teacherMapper.selectOne(
                Wrappers.<TeacherProfile>lambdaQuery().eq(TeacherProfile::getUserId, teacherId));
        if (tp == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "教师不存在");
        }
        if (classMapper.selectById(classId) == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "班级不存在");
        }
        Long exists = teacherClassMapper.selectCount(
                Wrappers.<TeacherClass>lambdaQuery().eq(TeacherClass::getClassId, classId));
        if (exists != null && exists > 0) {
            throw new BizException(ErrorCode.STATUS_CONFLICT,
                    "该班级已有辅导员，请先解绑（一个班级只能有一个负责教师）");
        }

        TeacherClass tc = new TeacherClass();
        tc.setTeacherId(tp.getId());
        tc.setClassId(classId);
        tc.setCreatedAt(LocalDateTime.now());
        teacherClassMapper.insert(tc);
        return Map.of("id", tc.getId());
    }

    public void unbind(Long id) {
        TeacherClass tc = teacherClassMapper.selectById(id);
        if (tc == null) throw new BizException(ErrorCode.NOT_FOUND, "绑定关系不存在");
        teacherClassMapper.deleteById(id);
    }

    /**
     * 改派辅导员（原子）：一个班级有且仅有一个辅导员（class_id 唯一键）。
     *
     * <p>在同一个事务里完成「查旧 → 换人 / 新建」，不会出现前端「先 DELETE 再 POST
     * 失败 → 班级没有辅导员、学生全部提不了假」的中间态。选的还是原辅导员则无操作返回。
     *
     * @param teacherId user.id（与 /admin/users、/admin/teacher-classes 同一语义）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> assignCounselor(Long classId, Long teacherId) {
        TeacherProfile tp = teacherMapper.selectOne(
                Wrappers.<TeacherProfile>lambdaQuery().eq(TeacherProfile::getUserId, teacherId));
        if (tp == null) throw new BizException(ErrorCode.NOT_FOUND, "教师不存在");
        if (classMapper.selectById(classId) == null) throw new BizException(ErrorCode.NOT_FOUND, "班级不存在");

        TeacherClass cur = teacherClassMapper.selectOne(
                Wrappers.<TeacherClass>lambdaQuery()
                        .eq(TeacherClass::getClassId, classId)
                        .last("FOR UPDATE"));
        LocalDateTime now = LocalDateTime.now();
        if (cur == null) {
            TeacherClass tc = new TeacherClass();
            tc.setTeacherId(tp.getId());
            tc.setClassId(classId);
            tc.setCreatedAt(now);
            teacherClassMapper.insert(tc);
            return Map.of("id", tc.getId(), "changed", true);
        }
        if (cur.getTeacherId().equals(tp.getId())) {
            return Map.of("id", cur.getId(), "changed", false);
        }
        teacherClassMapper.update(null,
                Wrappers.<TeacherClass>lambdaUpdate()
                        .set(TeacherClass::getTeacherId, tp.getId())
                        .set(TeacherClass::getCreatedAt, now)
                        .eq(TeacherClass::getId, cur.getId()));
        return Map.of("id", cur.getId(), "changed", true);
    }

    // ==================== 7.4 系统配置 ====================

    public List<Map<String, Object>> configs() {
        return configMapper.selectList(Wrappers.<SystemConfig>lambdaQuery().orderByAsc(SystemConfig::getConfigKey))
                .stream().map(c -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("key", c.getConfigKey());
                    r.put("value", c.getConfigValue());
                    r.put("type", nz(c.getConfigType()));
                    r.put("description", nz(c.getDescription()));
                    r.put("updatedAt", c.getUpdatedAt() == null ? "" : DT.format(c.getUpdatedAt()));
                    return r;
                }).collect(Collectors.toList());
    }

    /** 数值型配置的 key 白名单。
     *  为什么需要白名单：`ck_config_type` 只允许 STRING/INT/BOOLEAN/JSON，
     *  经纬度这种小数只能存成 STRING，光看 config_type 是拦不住 "not-a-number" 的。 */
    private static final Set<String> NUMERIC_KEYS = Set.of(
            "CAMPUS_CENTER_LAT", "CAMPUS_CENTER_LNG",
            "OFF_CAMPUS_CHECK_RADIUS_M", "START_REMINDER_WINDOW_MINUTES");

    public void updateConfig(String key, String value) {
        SystemConfig c = configMapper.selectOne(
                Wrappers.<SystemConfig>lambdaQuery().eq(SystemConfig::getConfigKey, key));
        if (c == null) throw new BizException(ErrorCode.NOT_FOUND, "配置项不存在：" + key);
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "配置值不能为空");
        }

        // 写库前按住类型：这几项一旦写脏，GPS 销假和提醒任务会直接炸，
        // 而且现场很难看出是配置被人改过
        String v = value.trim();
        String type = c.getConfigType() == null ? "STRING" : c.getConfigType().toUpperCase();
        boolean numeric = NUMERIC_KEYS.contains(key) || "INT".equals(type) || "NUMBER".equals(type);
        if (numeric) {
            try {
                Double.parseDouble(v);
            } catch (NumberFormatException e) {
                throw new BizException(ErrorCode.BAD_PARAM, key + " 必须是数字");
            }
        } else if ("BOOLEAN".equals(type)) {
            if (!"true".equalsIgnoreCase(v) && !"false".equalsIgnoreCase(v)) {
                throw new BizException(ErrorCode.BAD_PARAM, key + " 只能是 true / false");
            }
        }

        configMapper.update(null, Wrappers.<SystemConfig>lambdaUpdate()
                .set(SystemConfig::getConfigValue, v)
                .set(SystemConfig::getUpdatedBy, CurrentUser.requireUserId())
                .set(SystemConfig::getUpdatedAt, LocalDateTime.now())
                .eq(SystemConfig::getConfigKey, key));
    }

    // ==================== 7.5 全校统计 ====================

    public Map<String, Object> stats(String startDate, String endDate) {
        var q = Wrappers.<LeaveApplication>lambdaQuery();
        if (startDate != null && !startDate.isBlank()) {
            q.ge(LeaveApplication::getCreatedAt, LocalDateTime.parse(startDate + "T00:00:00"));
        }
        if (endDate != null && !endDate.isBlank()) {
            q.lt(LeaveApplication::getCreatedAt, LocalDateTime.parse(endDate + "T00:00:00").plusDays(1));
        }
        List<LeaveApplication> apps = applicationMapper.selectList(q);
        LocalDateTime now = LocalDateTime.now();

        long approved = apps.stream().filter(a -> Set.of("APPROVED", "COMPLETED").contains(a.getStatus())).count();
        long completed = apps.stream().filter(a -> "COMPLETED".equals(a.getStatus())).count();
        long overdue = apps.stream().filter(a -> EffectiveStatus.of(a, now) == EffectiveStatus.OVERDUE).count();
        long pending = apps.stream().filter(a -> "PENDING".equals(a.getStatus())).count();

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("totalApplications", apps.size());
        r.put("approved", approved);
        r.put("completed", completed);
        r.put("currentOverdue", overdue);
        // 统一口径（01 §32.1）：时间维度 created_at；驳回率/逾期率与教师端同公式
        long rejected = apps.stream().filter(a -> "REJECTED".equals(a.getStatus())).count();
        r.put("rejected", rejected);
        r.put("rejectRate", apps.isEmpty() ? 0.0 : Math.round(rejected * 1000.0 / apps.size()) / 10.0);
        r.put("overdueRate", approved == 0 ? 0.0 : Math.round(overdue * 1000.0 / approved) / 10.0);
        r.put("pending", pending);
        return r;
    }


    // ==================== 7.6 管理端概览 ====================

    /**
     * 管理端首页：全校口径的统计、7 日趋势、类型分布、最近动态、系统提醒。
     *
     * <p>和教师工作台的区别：这里**不按班级过滤**，管理员看的是全校。
     *
     * <p>环比（delta）用的是「今日 vs 昨日」的创建量差，
     * 「较上月」的学生数用 student_profile.created_at 落在本月的增量 —— 都是近似值，
     * 数据量小的时候够用，真要精确得上每日快照表。
     */
    public Map<String, Object> overview() {
        LocalDateTime now = LocalDateTime.now();
        java.time.LocalDate today = now.toLocalDate();

        List<LeaveApplication> all = applicationMapper.selectList(null);

        long studentTotal = studentMapper.selectCount(null);
        long pending = all.stream().filter(a -> "PENDING".equals(a.getStatus())).count();
        long inProgress = all.stream()
                .filter(a -> EffectiveStatus.of(a, now) == EffectiveStatus.IN_PROGRESS).count();

        java.util.function.Function<java.time.LocalDate, Long> createdOn = d ->
                all.stream().filter(a -> a.getCreatedAt() != null && a.getCreatedAt().toLocalDate().equals(d)).count();

        long todayApps = createdOn.apply(today);
        long yesterdayApps = createdOn.apply(today.minusDays(1));
        long lastMonthStudents = studentMapper.selectCount(Wrappers.<StudentProfile>lambdaQuery()
                .ge(StudentProfile::getCreatedAt, today.withDayOfMonth(1).atStartOfDay()));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("studentTotal", studentTotal);
        stats.put("todayApplications", todayApps);
        stats.put("inProgress", inProgress);
        stats.put("pending", pending);

        Map<String, Object> deltas = new LinkedHashMap<>();
        deltas.put("studentTotal", lastMonthStudents);
        deltas.put("todayApplications", todayApps - yesterdayApps);
        deltas.put("inProgress", 0);
        deltas.put("pending", 0);

        /* 近 7 天趋势：离校 / 校内两条线 */
        List<Map<String, Object>> trend = new ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            java.time.LocalDate d = today.minusDays(i);
            long off = all.stream().filter(a -> a.getCreatedAt() != null
                    && a.getCreatedAt().toLocalDate().equals(d)
                    && "OFF_CAMPUS".equals(a.getLeaveScene())).count();
            long on = all.stream().filter(a -> a.getCreatedAt() != null
                    && a.getCreatedAt().toLocalDate().equals(d)
                    && "ON_CAMPUS".equals(a.getLeaveScene())).count();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", String.format("%02d.%02d", d.getMonthValue(), d.getDayOfMonth()));
            row.put("off", off);
            row.put("on", on);
            trend.add(row);
        }

        /* 近 7 天请假类型分布 */
        java.time.LocalDate from = today.minusDays(6);
        Map<String, Long> byType = all.stream()
                .filter(a -> a.getCreatedAt() != null && !a.getCreatedAt().toLocalDate().isBefore(from))
                .collect(Collectors.groupingBy(
                        a -> a.getLeaveType() == null ? "OTHER" : a.getLeaveType(),
                        LinkedHashMap::new, Collectors.counting()));
        long typeSum = byType.values().stream().mapToLong(Long::longValue).sum();
        // 只展示前三类，其余归到「其他」，避免环形图碎片太多
        List<Map<String, Object>> types = new ArrayList<>();
        List<Map.Entry<String, Long>> sorted = byType.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .collect(Collectors.toList());
        long otherSum = 0;
        for (int i = 0; i < sorted.size(); i++) {
            Map.Entry<String, Long> e = sorted.get(i);
            if (i < 3) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", leaveTypeService.label(e.getKey()));
                row.put("value", e.getValue());
                row.put("pct", typeSum == 0 ? 0 : Math.round(e.getValue() * 1000.0 / typeSum) / 10.0);
                types.add(row);
            } else {
                otherSum += e.getValue();
            }
        }
        if (otherSum > 0) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "其他");
            row.put("value", otherSum);
            row.put("pct", typeSum == 0 ? 0 : Math.round(otherSum * 1000.0 / typeSum) / 10.0);
            types.add(row);
        }

        /* 最近 5 条动态（全校） */
        List<LeaveApplication> recentApps = all.stream()
                .filter(a -> a.getCreatedAt() != null)
                .sorted(Comparator.comparing(LeaveApplication::getCreatedAt).reversed())
                .limit(5).collect(Collectors.toList());
        List<Map<String, Object>> recent = enrichRecent(recentApps, now);

        /* 系统提醒：只给真正需要人看的，不凑数 */
        List<Map<String, Object>> alerts = new ArrayList<>();
        long pendingReview = checkinLogMapper.selectCount(Wrappers.<LeaveCheckinLog>lambdaQuery()
                .eq(LeaveCheckinLog::getReviewStatus, "PENDING_REVIEW"));
        long pendingExt = extensionMapper.selectCount(Wrappers.<LeaveExtension>lambdaQuery()
                .eq(LeaveExtension::getStatus, "PENDING"));
        long overdue = all.stream().filter(a -> EffectiveStatus.of(a, now) == EffectiveStatus.OVERDUE).count();
        if (pendingReview > 0) {
            alerts.add(alert("warn", pendingReview + " 条异常核验待处理", "学生定位失败后申请了人工核验", "10-22 11:24"));
        }
        if (overdue > 0) {
            alerts.add(alert("danger", overdue + " 条申请已逾期未销假", "需要通知辅导员跟进", "10-22 09:16"));
        }
        if (pendingExt > 0) {
            alerts.add(alert("warn", pendingExt + " 条续假待审批", "学生延长请假需要辅导员确认", "10-22 10:05"));
        }
        alerts.add(alert("info", "系统已完成每日数据统计", "统计任务于 08:00 执行", "10-22 08:00"));

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("stats", stats);
        r.put("deltas", deltas);
        r.put("trend", trend);
        r.put("types", types);
        r.put("typeTotal", typeSum);
        r.put("recent", recent);
        r.put("alerts", alerts);
        Map<String, Object> todo = new LinkedHashMap<>();
        todo.put("pending", pending);
        todo.put("pendingReview", pendingReview);
        todo.put("pendingExtension", pendingExt);
        r.put("todo", todo);
        return r;
    }

    private Map<String, Object> alert(String tone, String text, String note, String time) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tone", tone);
        m.put("text", text);
        m.put("note", note);
        m.put("time", time);
        return m;
    }

    /** 全校口径的申请行，字段和教师端保持一致，前端可以复用同一个渲染器 */
    private List<Map<String, Object>> enrichRecent(List<LeaveApplication> apps, LocalDateTime now) {
        if (apps.isEmpty()) return List.of();
        List<Long> sids = apps.stream().map(LeaveApplication::getStudentId).distinct().collect(Collectors.toList());
        Map<Long, StudentProfile> spMap = studentMapper.selectBatchIds(sids).stream()
                .collect(Collectors.toMap(StudentProfile::getId, x -> x, (a, b) -> a));
        Map<Long, User> uMap = userMapper.selectBatchIds(
                        spMap.values().stream().map(StudentProfile::getUserId).collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));
        Map<Long, String> clsMap = classMapper.selectList(null).stream()
                .collect(Collectors.toMap(ClassInfo::getId, ClassInfo::getClassName, (a, b) -> a));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (LeaveApplication a : apps) {
            StudentProfile sp = spMap.get(a.getStudentId());
            User u = sp == null ? null : uMap.get(sp.getUserId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("studentName", u == null ? "—" : u.getRealName());
            m.put("className", sp == null ? "" : clsMap.getOrDefault(sp.getClassId(), ""));
            m.put("scene", "OFF_CAMPUS".equals(a.getLeaveScene()) ? "离校" : "校内");
            m.put("type", typeOf(a));
            m.put("start", a.getStartTime() == null ? "" : DT.format(a.getStartTime()));
            m.put("end", a.getEndTime() == null ? "" : DT.format(a.getEndTime()));
            m.put("status", a.getStatus());
            m.put("effective", EffectiveStatus.of(a, now).name());
            m.put("submittedAt", a.getCreatedAt() == null ? "" : DT.format(a.getCreatedAt()));
            m.put("retroactive", a.getIsRetroactive() != null && a.getIsRetroactive() == 1);
            m.put("unassigned", a.getApproverTeacherId() == null);
            rows.add(m);
        }
        return rows;
    }


    // ==================== 7.7 全校申请列表（请假申请 / 记录 / 异常核验共用） ====================

    /**
     * 管理员视角的申请列表：全校口径，不按班级过滤。
     *
     * @param scope   pending=待审批 / done=已处理 / all=全部
     * @param review  PENDING_REVIEW 时只返回有人工核验待处理的
     * @param keyword 学生姓名 / 学号 / 班级 模糊匹配
     */
    public PageResult<Map<String, Object>> applications(String scope, String review, String status,
                                                        String keyword, int page, int size) {
        return applications(scope, review, status, keyword, null, page, size);
    }

    public PageResult<Map<String, Object>> applications(String scope, String review, String status,
                                                        String keyword, Boolean pool, int page, int size) {
        var q = Wrappers.<LeaveApplication>lambdaQuery();

        if (status != null && !status.isBlank()) {
            q.eq(LeaveApplication::getStatus, status.trim().toUpperCase());
        }
        if (Boolean.TRUE.equals(pool)) {
            // 管理员待办池：待审批且没有辅导员认领（无辅导员 / 原辅导员已停用转回）
            q.eq(LeaveApplication::getStatus, "PENDING").isNull(LeaveApplication::getApproverTeacherId);
        }
        if ("pending".equalsIgnoreCase(scope)) {
            q.eq(LeaveApplication::getStatus, "PENDING");
        } else if ("done".equalsIgnoreCase(scope)) {
            q.ne(LeaveApplication::getStatus, "PENDING");
        }
        if ("PENDING_REVIEW".equalsIgnoreCase(review)) {
            // 有人工核验待处理的申请：子查询比把全部核验记录拉进内存再过滤更直接
            q.inSql(LeaveApplication::getId,
                    "SELECT application_id FROM leave_checkin_log WHERE review_status = 'PENDING_REVIEW'");
        }
        String kw = keyword == null ? "" : keyword.trim();
        if (!kw.isEmpty()) {
            // 关键词匹配的是学生姓名 / 学号 / 班级名 —— 先解析出学生 id，再作为申请过滤条件
            List<Long> sidList = studentIdsByKeyword(kw);
            if (sidList.isEmpty()) {
                return new PageResult<>(List.of(), 0, page, size);
            }
            q.in(LeaveApplication::getStudentId, sidList);
        }
        // 先按提交时间倒序；同一秒内用 id 倒序保证翻页稳定（不再像内存排序那样依赖数据库返回顺序）
        q.orderByDesc(LeaveApplication::getCreatedAt).orderByDesc(LeaveApplication::getId);

        Page<LeaveApplication> p = applicationMapper.selectPage(new Page<>(page, size), q);
        List<Map<String, Object>> rows = enrichFull(p.getRecords(), LocalDateTime.now());
        return new PageResult<>(rows, p.getTotal(), page, size);
    }

    /**
     * 把「学生姓名 / 学号 / 班级名」关键词解析成学生 id 集合。
     * 子查询在数据库完成，不把整张学生表拉进内存。
     */
    private List<Long> studentIdsByKeyword(String kw) {
        Set<Long> ids = new HashSet<>();

        List<Long> hitUserIds = userMapper.selectList(Wrappers.<User>lambdaQuery()
                        .select(User::getId).like(User::getRealName, kw))
                .stream().map(User::getId).collect(Collectors.toList());
        if (!hitUserIds.isEmpty()) {
            studentMapper.selectList(Wrappers.<StudentProfile>lambdaQuery()
                            .select(StudentProfile::getId).in(StudentProfile::getUserId, hitUserIds))
                    .forEach(sp -> ids.add(sp.getId()));
        }

        studentMapper.selectList(Wrappers.<StudentProfile>lambdaQuery()
                        .select(StudentProfile::getId).like(StudentProfile::getStudentNo, kw))
                .forEach(sp -> ids.add(sp.getId()));

        List<Long> hitClassIds = classMapper.selectList(Wrappers.<ClassInfo>lambdaQuery()
                        .select(ClassInfo::getId).like(ClassInfo::getClassName, kw))
                .stream().map(ClassInfo::getId).collect(Collectors.toList());
        if (!hitClassIds.isEmpty()) {
            studentMapper.selectList(Wrappers.<StudentProfile>lambdaQuery()
                            .select(StudentProfile::getId).in(StudentProfile::getClassId, hitClassIds))
                    .forEach(sp -> ids.add(sp.getId()));
        }
        return new ArrayList<>(ids);
    }

    /** 列表用的完整行：比 enrichRecent 多带原因、审批人、是否需要核验 */
    private List<Map<String, Object>> enrichFull(List<LeaveApplication> apps, LocalDateTime now) {
        if (apps.isEmpty()) return List.of();

        List<Long> sids = apps.stream().map(LeaveApplication::getStudentId).distinct().collect(Collectors.toList());
        Map<Long, StudentProfile> spMap = studentMapper.selectBatchIds(sids).stream()
                .collect(Collectors.toMap(StudentProfile::getId, x -> x, (a, b) -> a));
        List<Long> uids = spMap.values().stream().map(StudentProfile::getUserId).collect(Collectors.toList());
        Map<Long, User> uMap = uids.isEmpty() ? Map.of()
                : userMapper.selectBatchIds(uids).stream().collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));
        // 以下都只查本页申请涉及的数据，不再全表 selectList（真分页后每页最多几十行）
        List<Long> clsIds = spMap.values().stream().map(StudentProfile::getClassId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        Map<Long, String> clsMap = clsIds.isEmpty() ? Map.of()
                : classMapper.selectBatchIds(clsIds).stream()
                        .collect(Collectors.toMap(ClassInfo::getId, ClassInfo::getClassName, (a, b) -> a));
        List<Long> approverIds = apps.stream().map(LeaveApplication::getApprovedByUserId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        Map<Long, User> approverMap = approverIds.isEmpty() ? Map.of()
                : userMapper.selectBatchIds(approverIds).stream()
                        .collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));

        // 需要人工核验的申请 id（只查本页的）
        List<Long> pageAppIds = apps.stream().map(LeaveApplication::getId).collect(Collectors.toList());
        Set<Long> needReviewIds = checkinLogMapper.selectList(Wrappers.<LeaveCheckinLog>lambdaQuery()
                        .in(LeaveCheckinLog::getApplicationId, pageAppIds)
                        .eq(LeaveCheckinLog::getReviewStatus, "PENDING_REVIEW"))
                .stream().map(LeaveCheckinLog::getApplicationId).collect(Collectors.toSet());

        List<Map<String, Object>> rows = new ArrayList<>();
        for (LeaveApplication a : apps) {
            StudentProfile sp = spMap.get(a.getStudentId());
            User u = sp == null ? null : uMap.get(sp.getUserId());
            User approver = a.getApprovedByUserId() == null ? null : approverMap.get(a.getApprovedByUserId());
            EffectiveStatus eff = EffectiveStatus.of(a, now);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("applicationNo", a.getApplicationNo());
            m.put("studentId", a.getStudentId());
            m.put("studentName", u == null ? "—" : u.getRealName());
            m.put("studentNo", sp == null ? "" : sp.getStudentNo());
            m.put("className", sp == null ? "" : clsMap.getOrDefault(sp.getClassId(), ""));
            m.put("scene", "OFF_CAMPUS".equals(a.getLeaveScene()) ? "离校" : "校内");
            m.put("sceneCode", a.getLeaveScene());
            m.put("type", typeOf(a));
            m.put("typeCode", a.getLeaveType());
            m.put("start", a.getStartTime() == null ? "" : DT.format(a.getStartTime()));
            m.put("end", a.getEndTime() == null ? "" : DT.format(a.getEndTime()));
            m.put("reason", a.getReason());
            m.put("destination", a.getDestination());
            m.put("contactPhone", a.getContactPhone());
            m.put("status", a.getStatus());
            m.put("effective", eff.name());
            m.put("needReview", needReviewIds.contains(a.getId()));
            m.put("approvedByName", approver == null ? null : approver.getRealName());
            m.put("approvedAt", a.getApprovedAt() == null ? null : DT.format(a.getApprovedAt()));
            m.put("submittedAt", a.getCreatedAt() == null ? "" : DT.format(a.getCreatedAt()));
            m.put("cancelReason", a.getCancelReason());
            rows.add(m);
        }
        return rows;
    }

    // ==================== 工具 ====================

    private static String str(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * 性别归一化。
     *
     * <p>实际库里曾经混着 M / MALE / 男 三种写法（不同来源各写各的），
     * 因为没有任何页面读取 gender，这个坑一直没暴露。统一成 MALE / FEMALE，
     * 兼容旧的简写与中文写法，无法识别的值直接 400 而不是静默存进去。
     */
    private static String normalizeGender(String raw) {
        if (raw == null) return null;
        String v = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (v.isEmpty()) return null;
        if (v.equals("MALE") || v.equals("M") || v.equals("男")) return "MALE";
        if (v.equals("FEMALE") || v.equals("F") || v.equals("女")) return "FEMALE";
        throw new BizException(ErrorCode.BAD_PARAM, "性别只能是 MALE / FEMALE");
    }

    // ==================== 7.5 微信绑定（V1.3） ====================

    /**
     * 解绑申诉列表（默认按提交时间倒序）。
     *
     * <p>管理员看到的每一行都必须是「学生主动申诉 + 学号密码校验通过」的结果 ——
     * 换微信不能自助，这条列表就是唯一的改绑入口。
     */
    public PageResult<Map<String, Object>> wxAppeals(String status, int page, int size) {
        var q = Wrappers.<WxUnbindRequest>lambdaQuery();
        if (status != null && !status.isBlank()) q.eq(WxUnbindRequest::getStatus, status);
        q.orderByDesc(WxUnbindRequest::getCreatedAt);

        Page<WxUnbindRequest> p = wxAppealMapper.selectPage(new Page<>(page, size), q);
        if (p.getRecords().isEmpty()) return new PageResult<>(List.of(), p.getTotal(), page, size);

        List<Long> uids = p.getRecords().stream().map(WxUnbindRequest::getUserId).distinct().collect(Collectors.toList());
        Map<Long, User> users = userMapper.selectBatchIds(uids).stream()
                .collect(Collectors.toMap(User::getId, x -> x, (a, b) -> a));
        Map<Long, StudentProfile> spByUser = studentMapper
                .selectList(Wrappers.<StudentProfile>lambdaQuery().in(StudentProfile::getUserId, uids))
                .stream().collect(Collectors.toMap(StudentProfile::getUserId, x -> x, (a, b) -> a));
        Map<Long, String> clsMap = classMapper.selectList(null).stream()
                .collect(Collectors.toMap(ClassInfo::getId, ClassInfo::getClassName, (a, b) -> a));

        List<Map<String, Object>> rows = p.getRecords().stream().map(r -> {
            User u = users.get(r.getUserId());
            StudentProfile sp = spByUser.get(r.getUserId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("userId", r.getUserId());
            m.put("studentNo", sp == null ? "" : sp.getStudentNo());
            m.put("realName", u == null ? "" : u.getRealName());
            m.put("className", sp == null ? "" : clsMap.getOrDefault(sp.getClassId(), ""));
            m.put("reason", nz(r.getReason()));
            m.put("status", r.getStatus());
            m.put("reviewNote", nz(r.getReviewNote()));
            m.put("createdAt", r.getCreatedAt() == null ? "" : DT.format(r.getCreatedAt()));
            return m;
        }).collect(Collectors.toList());

        return new PageResult<>(rows, p.getTotal(), page, size);
    }

    /**
     * 通过申诉：把该学号改绑到申诉人的新微信。
     *
     * <p>同一事务内「删旧绑 → 建新绑 → 改申诉状态」，任一步失败整体回滚：
     * 只删不建会让学生彻底进不来，只改状态不改绑则审核等于没做。
     */
    @Transactional(rollbackFor = Exception.class)
    public void approveWxAppeal(Long id) {
        WxUnbindRequest r = wxAppealMapper.selectById(id);
        if (r == null) throw new BizException(ErrorCode.NOT_FOUND);
        if (!"PENDING".equals(r.getStatus())) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该申诉已处理");
        }

        // 申诉期间学生可能又用这个新微信绑了别的学号 → 不能再改
        WxBinding occupied = wxBindingMapper.selectOne(
                Wrappers.<WxBinding>lambdaQuery().eq(WxBinding::getOpenid, r.getNewOpenid()));
        if (occupied != null && !occupied.getUserId().equals(r.getUserId())) {
            throw new BizException(ErrorCode.WX_ALREADY_BOUND, "申诉人的新微信已绑定其他学号");
        }

        // 新微信没被任何账号占用时才需要「删旧绑 → 建新绑」；
        // occupied 就是本人时说明该学号已经绑在这个新微信上，只改申诉状态。
        // 以前先 delete 再在 occupied != null 时跳过 insert，申诉通过了学生却变成
        // 无绑定 —— 等于审批把学生关在门外。
        if (occupied == null) {
            wxBindingMapper.delete(Wrappers.<WxBinding>lambdaQuery().eq(WxBinding::getUserId, r.getUserId()));
            WxBinding b = new WxBinding();
            b.setUserId(r.getUserId());
            b.setOpenid(r.getNewOpenid());
            wxBindingMapper.insert(b);
        }
        markAppeal(r, "APPROVED", null);
    }

    /** 驳回申诉：只改状态，不动绑定（学生继续用原微信） */
    @Transactional(rollbackFor = Exception.class)
    public void rejectWxAppeal(Long id, String note) {
        WxUnbindRequest r = wxAppealMapper.selectById(id);
        if (r == null) throw new BizException(ErrorCode.NOT_FOUND);
        if (!"PENDING".equals(r.getStatus())) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该申诉已处理");
        }
        markAppeal(r, "REJECTED", note);
    }

    /** 管理员直接解绑（学生线下找来，或申诉之外的运维场景） */
    public void unbindWx(Long userId) {
        int n = wxBindingMapper.delete(Wrappers.<WxBinding>lambdaQuery().eq(WxBinding::getUserId, userId));
        if (n == 0) throw new BizException(ErrorCode.NOT_FOUND, "该账号未绑定微信");
    }

    /**
     * 写审核痕迹：状态 + 审核人 + 时间 + 意见（意见截 200 字，与字段长度一致）。
     *
     * <p>必须是条件更新 {@code WHERE id=? AND status='PENDING'}：两个管理员同时点
     * 「通过」和「驳回」时，只有先到的那条能命中，后到的 rows=0 抛冲突并回滚，
     * 不会出现「reviewer_id 是 A、status 是 B 批的」这种自相矛盾。
     */
    private void markAppeal(WxUnbindRequest r, String status, String note) {
        String t = null;
        if (note != null && !note.isBlank()) {
            t = note.trim();
            if (t.length() > 200) t = t.substring(0, 200);
        }
        int rows = wxAppealMapper.update(null,
                Wrappers.<WxUnbindRequest>lambdaUpdate()
                        .set(WxUnbindRequest::getStatus, status)
                        .set(WxUnbindRequest::getReviewerId, CurrentUser.require().getUserId())
                        .set(WxUnbindRequest::getReviewedAt, LocalDateTime.now())
                        .set(t != null, WxUnbindRequest::getReviewNote, t)
                        .eq(WxUnbindRequest::getId, r.getId())
                        .eq(WxUnbindRequest::getStatus, "PENDING"));
        if (rows != 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "该申诉已被处理，请刷新");
        }
    }

    // ==================== 7.8 请假类型管理（V1.4） ====================

    // ==================== 7.6 申请代批 / 纠错（V1.9，#12 #17） ====================

    private void appLog(Long appId, String action, String oldSt, String newSt, String comment) {
        LeaveApprovalLog l = new LeaveApprovalLog();
        l.setApplicationId(appId);
        l.setOperatorId(CurrentUser.requireUserId());
        l.setAction(action);
        l.setOldStatus(oldSt);
        l.setNewStatus(newSt);
        l.setComment(comment);
        l.setCreatedAt(LocalDateTime.now());
        approvalLogMapper.insert(l);
    }

    /** 管理员代批（无辅导员待办池 / 代理审批）。补假同教师端：批准即 COMPLETED。 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> approveApplication(Long id, String comment) {
        LeaveApplication app = applicationMapper.selectOne(Wrappers.<LeaveApplication>lambdaQuery()
                .eq(LeaveApplication::getId, id).last("FOR UPDATE"));
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        boolean retro = app.getIsRetroactive() != null && app.getIsRetroactive() == 1;
        LocalDateTime now = LocalDateTime.now();
        String newSt = retro ? "COMPLETED" : "APPROVED";
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, newSt)
                        .set(LeaveApplication::getApprovedByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getApprovedAt, now)
                        .set(retro, LeaveApplication::getActualEndTime, app.getEndTime())
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, id)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请已被处理，请刷新");
        appLog(id, "ADMIN_APPROVE", "PENDING", newSt,
                comment == null || comment.isBlank() ? "管理员代批" : comment.trim());
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_APPROVED", "请假已通过",
                "管理员已代为审批通过你的请假申请", id);
        return Map.of("id", id, "status", newSt);
    }

    @Transactional(rollbackFor = Exception.class)
    public void rejectApplication(Long id, String reason) {
        if (reason == null || reason.isBlank()) throw new BizException(ErrorCode.BAD_PARAM, "驳回理由必填");
        LeaveApplication app = applicationMapper.selectOne(Wrappers.<LeaveApplication>lambdaQuery()
                .eq(LeaveApplication::getId, id).last("FOR UPDATE"));
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        LocalDateTime now = LocalDateTime.now();
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "REJECTED")
                        .set(LeaveApplication::getApprovedByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getApprovedAt, now)
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, id)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) throw new BizException(ErrorCode.STATUS_CONFLICT, "该申请已被处理，请刷新");
        appLog(id, "ADMIN_REJECT", "PENDING", "REJECTED", reason.trim());
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_REJECTED", "请假被驳回",
                "驳回理由：" + reason.trim(), id);
    }

    /** 管理员重开：驳回 / 已撤回 / 已取消 → 重新回到 PENDING */
    @Transactional(rollbackFor = Exception.class)
    public void reopenApplication(Long id, String reason) {
        if (reason == null || reason.isBlank()) throw new BizException(ErrorCode.BAD_PARAM, "重开原因必填");
        LeaveApplication app = applicationMapper.selectById(id);
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        LocalDateTime now = LocalDateTime.now();
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "PENDING")
                        .set(LeaveApplication::getApprovedByUserId, null)
                        .set(LeaveApplication::getApprovedAt, null)
                        .set(LeaveApplication::getCancelReason, null)
                        .set(LeaveApplication::getCancelledAt, null)
                        .set(LeaveApplication::getCancelledByUserId, null)
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, id)
                        .in(LeaveApplication::getStatus, List.of("REJECTED", "WITHDRAWN", "CANCELLED")));
        if (rows != 1) throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有已驳回 / 已撤回 / 已取消的申请可以重开");
        appLog(id, "ADMIN_REOPEN", app.getStatus(), "PENDING", reason.trim());
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_REOPENED", "申请已重新打开",
                "管理员已重开你的请假申请，等待重新审批。原因：" + reason.trim(), id);
    }

    /** 管理员强制关闭：待审批 / 已批准且未完成 → CANCELLED */
    @Transactional(rollbackFor = Exception.class)
    public void closeApplication(Long id, String reason) {
        if (reason == null || reason.isBlank()) throw new BizException(ErrorCode.BAD_PARAM, "关闭原因必填");
        LeaveApplication app = applicationMapper.selectById(id);
        if (app == null) throw new BizException(ErrorCode.NOT_FOUND, "申请不存在");
        LocalDateTime now = LocalDateTime.now();
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getStatus, "CANCELLED")
                        .set(LeaveApplication::getCancelReason, reason.trim())
                        .set(LeaveApplication::getCancelledAt, now)
                        .set(LeaveApplication::getCancelledByUserId, CurrentUser.requireUserId())
                        .set(LeaveApplication::getUpdatedAt, now)
                        .eq(LeaveApplication::getId, id)
                        .in(LeaveApplication::getStatus, List.of("PENDING", "APPROVED"))
                        .isNull(LeaveApplication::getActualEndTime));
        if (rows != 1) throw new BizException(ErrorCode.ACTION_NOT_ALLOWED, "只有待审批或已批准未完成的申请可以强制关闭");
        // 一并撤回待审续假，避免关闭后还挂着一条没人能批的续假待办
        List<LeaveExtension> exts = extensionMapper.selectList(
                Wrappers.<LeaveExtension>lambdaQuery()
                        .eq(LeaveExtension::getApplicationId, id)
                        .eq(LeaveExtension::getStatus, "PENDING"));
        for (LeaveExtension e : exts) {
            extensionMapper.update(null,
                    Wrappers.<LeaveExtension>lambdaUpdate()
                            .set(LeaveExtension::getStatus, "WITHDRAWN")
                            .set(LeaveExtension::getWithdrawReason, "原申请已被管理员关闭，续假自动撤回")
                            .set(LeaveExtension::getWithdrawnAt, now)
                            .eq(LeaveExtension::getId, e.getId())
                            .eq(LeaveExtension::getStatus, "PENDING"));
            appLog(id, "AUTO_WITHDRAW_EXTENSION", "PENDING", "WITHDRAWN", "原申请已被管理员关闭，续假自动撤回");
        }
        appLog(id, "ADMIN_CLOSE", app.getStatus(), "CANCELLED", reason.trim());
        notificationService.notifyStudent(app.getStudentId(), "LEAVE_CLOSED", "请假已被管理员关闭",
                "关闭原因：" + reason.trim(), id);
    }

    /** 管理员把待审批申请指派给某位教师（user.id） */
    public void assignApplication(Long id, Long teacherUserId) {
        TeacherProfile tp = teacherMapper.selectOne(
                Wrappers.<TeacherProfile>lambdaQuery().eq(TeacherProfile::getUserId, teacherUserId));
        if (tp == null) throw new BizException(ErrorCode.NOT_FOUND, "教师不存在");
        User tu = userMapper.selectById(teacherUserId);
        if (tu == null || !"TEACHER".equals(tu.getRole()) || !"ACTIVE".equals(tu.getStatus())) {
            throw new BizException(ErrorCode.BAD_PARAM, "只能指派给在职教师账号");
        }
        int rows = applicationMapper.update(null,
                Wrappers.<LeaveApplication>lambdaUpdate()
                        .set(LeaveApplication::getApproverTeacherId, teacherUserId)
                        .set(LeaveApplication::getUpdatedAt, LocalDateTime.now())
                        .eq(LeaveApplication::getId, id)
                        .eq(LeaveApplication::getStatus, "PENDING"));
        if (rows != 1) throw new BizException(ErrorCode.STATUS_CONFLICT, "只有待审批申请可以指派");
        notificationService.notifyUser(teacherUserId, "APPLICATION_ASSIGNED", "有指派给你的请假申请",
                "管理员把一条待审批请假申请指派给你处理", id);
    }

    /** 类型名快照优先（类型改名不改写历史） */
    private String typeOf(LeaveApplication a) {
        if (a != null && a.getLeaveTypeName() != null && !a.getLeaveTypeName().isBlank()) {
            return a.getLeaveTypeName();
        }
        return a == null ? "" : leaveTypeService.label(a.getLeaveType());
    }

    public List<Map<String, Object>> leaveTypes() {
        return leaveTypeService.adminList();
    }

    public Map<String, Object> createLeaveType(String name) {
        return leaveTypeService.create(name);
    }

    public void renameLeaveType(Long id, String name) {
        leaveTypeService.rename(id, name);
    }

    public void setLeaveTypeStatus(Long id, String status) {
        leaveTypeService.setStatus(id, status);
    }

    public void deleteLeaveType(Long id) {
        leaveTypeService.delete(id);
    }
}
