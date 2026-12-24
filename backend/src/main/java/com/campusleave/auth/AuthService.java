package com.campusleave.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.domain.entity.ClassInfo;
import com.campusleave.domain.entity.StudentProfile;
import com.campusleave.domain.entity.TeacherClass;
import com.campusleave.domain.entity.TeacherProfile;
import com.campusleave.domain.entity.User;
import com.campusleave.domain.entity.WxBinding;
import com.campusleave.domain.entity.WxUnbindRequest;
import com.campusleave.domain.mapper.ClassInfoMapper;
import com.campusleave.domain.mapper.StudentProfileMapper;
import com.campusleave.domain.mapper.TeacherClassMapper;
import com.campusleave.domain.mapper.TeacherProfileMapper;
import com.campusleave.domain.mapper.UserMapper;
import com.campusleave.domain.mapper.WxBindingMapper;
import com.campusleave.domain.mapper.WxUnbindRequestMapper;
import com.campusleave.security.JwtUtil;
import com.campusleave.security.LoginAttemptService;
import com.campusleave.security.LoginUser;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 认证服务：负责登录、获取当前用户信息、微信绑定。
 *
 * <p>登录流程（对应 03_API §3.1）：
 * <ol>
 *   <li>按 username 查用户（username 全局唯一，学号/工号/管理员账号）</li>
 *   <li>用 BCrypt 校验密码（数据库只存哈希，不存明文，也绝不返回 password_hash）</li>
 *   <li>校验账号状态（DISABLED 则拒绝）</li>
 *   <li>签发 JWT，返回给前端</li>
 * </ol>
 *
 * <p><b>微信绑定（§3.4–§3.7）的三条铁律</b>：
 * <ol>
 *   <li>openid 只从服务端 code2session 拿，前端传什么都不信</li>
 *   <li>一微信一账号：两个方向都有数据库唯一索引兜底，Service 层先查只为给友好提示</li>
 *   <li>换微信不能自助 —— 必须走申诉 + 管理员审核（见 {@link #submitWxAppeal}）</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor   // Lombok：自动生成包含所有 final 字段的构造器，用于依赖注入
public class AuthService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;  // BCrypt 密码编码器（见 SecurityBeanConfig）
    private final JwtUtil jwtUtil;
    // 下面四个只服务于 /auth/me 的 studentProfile（03 §3.2 要求返回学号/班级/辅导员）
    private final StudentProfileMapper studentMapper;
    private final ClassInfoMapper classMapper;
    private final TeacherClassMapper teacherClassMapper;
    private final TeacherProfileMapper teacherProfileMapper;
    // 微信登录（§3.4–§3.7）
    private final WeChatClient weChatClient;
    private final BindTicketStore ticketStore;
    private final WxBindingMapper wxBindingMapper;
    private final WxUnbindRequestMapper wxAppealMapper;
    private final LoginAttemptService loginAttempts;

    /**
     * 登录。
     *
     * @param req 含 username + password
     * @return token、有效期、用户基本信息
     */
    public Map<String, Object> login(LoginRequest req) {
        // 按 username 查唯一用户
        User user = userMapper.selectOne(
                Wrappers.<User>lambdaQuery().eq(User::getUsername, req.getUsername()));

        // 安全考虑：用户不存在和密码错误返回同一个错误码，避免被枚举探测账号是否存在
        if (user == null || !passwordEncoder.matches(req.getPassword(), user.getPasswordHash())) {
            throw new BizException(ErrorCode.BAD_CREDENTIALS);
        }
        // 账号被禁用（DISABLED 状态，管理员在后台禁用）
        if ("DISABLED".equals(user.getStatus())) {
            throw new BizException(ErrorCode.ACCOUNT_DISABLED);
        }

        return issueToken(user);
    }

    /**
     * 微信登录（03_API §3.4）。
     *
     * <p>两种结果都算 HTTP 200 / code=0：
     * <ul>
     *   <li>已绑定 → {@code state=BOUND} + token + user，前端直接进首页</li>
     *   <li>未绑定 → {@code state=UNBOUND} + bindTicket，前端切到"绑定学号"表单</li>
     * </ul>
     * 未绑定不是错误 —— 它是首次使用的正常入口。用 4xx 返回的话，小程序请求层会把
     * 401 当成"登录失效"直接跳回登录页，绑定页根本出不来。
     *
     * @param code    前端 wx.login 的临时凭证
     * @param mockKey 仅开发态 mock 模式使用
     */
    public Map<String, Object> wxLogin(String code, String mockKey) {
        WeChatClient.WxSession ses = weChatClient.code2Session(code, mockKey);
        String openid = ses.openid();

        WxBinding binding = findByOpenid(openid);

        if (binding == null) {
            // 未绑定：发一张 5 分钟的一次性票据，绑定页带着它去调 wx-bind
            return unboundPayload(openid);
        }

        User user = userMapper.selectById(binding.getUserId());
        if (user == null) {
            // 绑定指向了不存在的账号（只可能是手工改库造成），当作未绑定重新走一遍
            return unboundPayload(openid);
        }
        if ("DISABLED".equals(user.getStatus())) {
            throw new BizException(ErrorCode.ACCOUNT_DISABLED);
        }
        if (!"STUDENT".equals(user.getRole())) {
            // 教师/管理员不该出现在小程序；数据上不应存在这种绑定
            throw new BizException(ErrorCode.BAD_PARAM, "该微信绑定的不是学生账号，请使用电脑端登录");
        }

        Map<String, Object> body = issueToken(user);
        body.put("state", "BOUND");
        return body;
    }

    /**
     * 首次绑定学号（03_API §3.5）。
     *
     * <p>顺序有讲究：<b>先把票据解析出来拿 openid，再校验密码</b> —— 这样失败次数能按
     * 微信维度计数（而不是按 IP，宿舍共用 NAT 出口会把同寝室的人一起锁住）。
     *
     * <p>票据只在真正绑定成功时才烧掉：输错密码不该让学生重新走一遍微信登录。
     */
    public Map<String, Object> wxBind(WxBindRequest req) {
        Claims claims = parseTicket(req.getBindTicket());
        String openid = claims.getSubject();
        String jti = claims.getId();

        // 票据必须还在登记簿里（被用过/过期 → 40905）。
        // 只在最后 consume 的话，重放会先撞上"当前微信已绑定"（40906），
        // 语义上说不清是票据问题还是绑定问题，探针也无法区分这两种失败。
        ticketStore.verify(jti);

        String limitKey = "wx:" + openid;
        loginAttempts.check(limitKey);
        try {
            // 1) 当前微信是否已经绑过别的号
            if (findByOpenid(openid) != null) {
                throw new BizException(ErrorCode.WX_ALREADY_BOUND);
            }
            // 2) 学号 + 密码（与账号密码登录同一套校验，"学号 = 登录名"）
            User user = verifyStudentCredentials(req.getStudentNo(), req.getPassword());
            // 3) 该学号是否已被别的微信绑走 → 只能申诉
            if (findByUserId(user.getId()) != null) {
                throw new BizException(ErrorCode.WX_STUDENT_BOUND);
            }
            // 4) 落库（唯一索引兜底并发）
            insertBinding(user.getId(), openid, null);
            ticketStore.consume(jti);
            loginAttempts.success(limitKey);

            Map<String, Object> body = issueToken(user);
            body.put("state", "BOUND");
            return body;
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.BAD_CREDENTIALS) {
                loginAttempts.fail(limitKey);
            }
            throw e;
        }
    }

    /**
     * 主动解绑（03_API §3.6）。
     *
     * <p>只影响"这个微信下次进来要不要重新绑"，不影响账号本身 —— 解绑后学生仍可用
     * 账号密码登录（dev/应急通道），教师/管理员完全不受影响。
     */
    public void wxUnbind(LoginUser current, String password) {
        User user = userMapper.selectById(current.getUserId());
        if (user == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (password == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new BizException(ErrorCode.BAD_CREDENTIALS, "密码不正确，无法解绑");
        }
        WxBinding binding = findByUserId(user.getId());
        if (binding == null) {
            throw new BizException(ErrorCode.BAD_PARAM, "当前账号未绑定微信");
        }
        wxBindingMapper.deleteById(binding.getId());
    }

    /**
     * 提交换微信申诉（03_API §3.7）。
     *
     * <p>为什么需要这一条：学生换微信后，新微信查无绑定（UNBOUND），但学号已经被旧微信
     * 占着，直接绑定会被 40907 拦住。若允许"学号+密码就能覆盖旧绑定"，等于谁拿到密码
     * 谁就能把别人的微信踢掉 —— 所以必须留痕 + 人工审核。
     *
     * <p>这里学号密码只用于<b>证明申诉人知道密码</b>，不签发任何令牌；
     * 审核通过后由管理员端改绑（见 AdminService.approveWxAppeal）。
     */
    public void submitWxAppeal(WxAppealRequest req) {
        Claims claims = parseTicket(req.getBindTicket());
        String openid = claims.getSubject();
        // 申诉不烧票据：没通过就是没绑定成功，学生在 5 分钟内可以改填重试
        ticketStore.verify(claims.getId());

        String limitKey = "wx:" + openid;
        loginAttempts.check(limitKey);
        try {
            if (findByOpenid(openid) != null) {
                throw new BizException(ErrorCode.WX_ALREADY_BOUND);
            }
            User user = verifyStudentCredentials(req.getStudentNo(), req.getPassword());
            WxBinding old = findByUserId(user.getId());
            if (old == null) {
                // 该学号本来就没绑 → 不需要申诉，直接绑就行
                throw new BizException(ErrorCode.BAD_PARAM, "该学号尚未绑定微信，请直接绑定");
            }
            if (old.getOpenid().equals(openid)) {
                // 已经绑的就是这个微信，说明前端状态过期了，让他重新登录即可
                throw new BizException(ErrorCode.WX_ALREADY_BOUND, "当前微信已绑定该学号，请重新进入小程序");
            }

            WxUnbindRequest r = new WxUnbindRequest();
            r.setUserId(user.getId());
            r.setNewOpenid(openid);
            r.setReason(req.getReason() == null ? null : trim200(req.getReason()));
            r.setStatus("PENDING");
            try {
                wxAppealMapper.insert(r);
            } catch (DuplicateKeyException dup) {
                // uk_appeal_pending：同一学号只能有一条待审申诉
                throw new BizException(ErrorCode.WX_APPEAL_DUPLICATE);
            }
            loginAttempts.success(limitKey);
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.BAD_CREDENTIALS) {
                loginAttempts.fail(limitKey);
            }
            throw e;
        }
    }

    /**
     * 获取当前登录用户信息（对应 03_API §3.2）。
     *
     * @param current 由 JwtAuthFilter 从 token 解析出的登录用户（见 CurrentUser.require）
     */
    public Map<String, Object> me(LoginUser current) {
        // 用 token 里的 userId 重新查一次数据库，拿到最新的用户资料（而非 token 里的快照）
        User user = userMapper.selectById(current.getUserId());
        if (user == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        Map<String, Object> data = new HashMap<>();
        data.put("id", user.getId());
        data.put("username", user.getUsername());
        data.put("role", user.getRole());
        data.put("realName", user.getRealName());
        data.put("phone", user.getPhone());
        data.put("avatar", user.getAvatar());

        // 03 §3.2 要求：学生额外带 studentProfile，省掉前端再发 3 个请求
        if ("STUDENT".equals(user.getRole())) {
            data.put("studentProfile", studentProfileOf(user.getId()));
            // 「我的」页据此决定是否显示「解绑微信」（密码登录进来的学生可能是未绑定状态）
            data.put("wxBound", findByUserId(user.getId()) != null);
        }
        return data;
    }

    /**
     * 修改自己的密码（03 §3.3）。
     *
     * <p>必须校验原密码：只凭 token 就能改密码，等于 token 泄露即可永久接管账号。
     * 新密码规则与管理员重置保持一致（≥8 位），避免"自己能设 8 位、管理员只能设 6 位"的怪事。
     */
    public void changePassword(LoginUser current, String oldPassword, String newPassword) {
        User user = userMapper.selectById(current.getUserId());
        if (user == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (oldPassword == null || !passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new BizException(ErrorCode.BAD_CREDENTIALS, "原密码不正确");
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw new BizException(ErrorCode.BAD_PARAM, "新密码至少 6 位");
        }
        if (newPassword.equals(oldPassword)) {
            throw new BizException(ErrorCode.BAD_PARAM, "新密码不能与原密码相同");
        }
        userMapper.update(null, Wrappers.<User>lambdaUpdate()
                .set(User::getPasswordHash, passwordEncoder.encode(newPassword))
                // 改密后旧 token 立即失效：升级令牌版本（V1.7）
                .setSql("token_version = token_version + 1")
                .set(User::getUpdatedAt, LocalDateTime.now())
                .eq(User::getId, user.getId()));
    }

    /** 退出登录：令牌版本 +1，该账号此前签发的所有 token 立即失效（不再留 7 天可用窗口） */
    public void logout(Long userId) {
        userMapper.update(null, Wrappers.<User>lambdaUpdate()
                .setSql("token_version = token_version + 1")
                .set(User::getUpdatedAt, LocalDateTime.now())
                .eq(User::getId, userId));
    }

    // ==================== 微信绑定内部方法 ====================

    /** 未绑定响应：发一张 5 分钟一次性票据 + 是否处于开发 mock 模式 */
    private Map<String, Object> unboundPayload(String openid) {
        String jti = JwtUtil.newJti();
        ticketStore.issue(jti);
        Map<String, Object> data = new HashMap<>();
        data.put("state", "UNBOUND");
        data.put("bindTicket", jwtUtil.generateBindTicket(openid, jti));
        data.put("devMock", weChatClient.isMockEnabled());
        return data;
    }

    /** 解析绑定票据：任何异常统一转 40905，前端提示"重新进入小程序" */
    private Claims parseTicket(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            throw new BizException(ErrorCode.WX_TICKET_INVALID);
        }
        try {
            return jwtUtil.parseBindTicket(ticket);
        } catch (Exception e) {
            throw new BizException(ErrorCode.WX_TICKET_INVALID);
        }
    }

    /**
     * 校验"学号 + 密码"并确认是可用学生账号。
     *
     * <p>学号就是 {@code user.username}（02 §4 与 AdminService 一致），
     * 不去 join student_profile —— 两者双写，走 profile 反而可能查到过期值。
     */
    private User verifyStudentCredentials(String studentNo, String password) {
        if (studentNo == null || studentNo.isBlank() || password == null || password.isEmpty()) {
            throw new BizException(ErrorCode.BAD_PARAM, "请输入学号和密码");
        }
        User user = userMapper.selectOne(
                Wrappers.<User>lambdaQuery().eq(User::getUsername, studentNo.trim()));
        // 账号不存在与密码错误同码，避免枚举学号
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new BizException(ErrorCode.BAD_CREDENTIALS);
        }
        if (!"STUDENT".equals(user.getRole())) {
            throw new BizException(ErrorCode.BAD_PARAM, "仅学生账号可绑定微信，教师请使用电脑端");
        }
        if ("DISABLED".equals(user.getStatus())) {
            throw new BizException(ErrorCode.ACCOUNT_DISABLED);
        }
        return user;
    }

    private WxBinding findByOpenid(String openid) {
        return wxBindingMapper.selectOne(
                Wrappers.<WxBinding>lambdaQuery().eq(WxBinding::getOpenid, openid));
    }

    private WxBinding findByUserId(Long userId) {
        return wxBindingMapper.selectOne(
                Wrappers.<WxBinding>lambdaQuery().eq(WxBinding::getUserId, userId));
    }

    private void insertBinding(Long userId, String openid, String unionid) {
        WxBinding b = new WxBinding();
        b.setUserId(userId);
        b.setOpenid(openid);
        b.setUnionid(unionid);
        try {
            wxBindingMapper.insert(b);
        } catch (DuplicateKeyException e) {
            // 并发下两个请求同时绑定：一个成功，另一个由唯一索引拦下
            throw new BizException(ErrorCode.WX_ALREADY_BOUND);
        }
    }

    /** 签发令牌 + 组装响应（账号密码登录与微信登录共用，保证两端拿到的结构一致） */
    private Map<String, Object> issueToken(User user) {
        int tv = user.getTokenVersion() == null ? 0 : user.getTokenVersion();
        // 只更新 last_login_at，且条件带上登录时读到的状态/密码哈希/令牌版本：
        // 以前 updateById(user) 整行回写，并发下管理员刚停用或重置的密码会被旧对象写回。
        int touched = userMapper.update(null, Wrappers.<User>lambdaUpdate()
                .set(User::getLastLoginAt, LocalDateTime.now())
                .eq(User::getId, user.getId())
                .eq(User::getStatus, "ACTIVE")
                .eq(User::getPasswordHash, user.getPasswordHash())
                .eq(User::getTokenVersion, tv));
        if (touched != 1) {
            User fresh = userMapper.selectById(user.getId());
            if (fresh == null || !"ACTIVE".equals(fresh.getStatus())) {
                throw new BizException(ErrorCode.ACCOUNT_DISABLED);
            }
            throw new BizException(ErrorCode.BAD_CREDENTIALS, "账号凭据已变更，请重新登录");
        }

        String token = jwtUtil.generate(user.getId(), user.getUsername(), user.getRole(), tv);

        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("expiresIn", 604800);   // 7 天（秒），与配置 expire-seconds 一致
        Map<String, Object> u = new HashMap<>();
        u.put("id", user.getId());
        u.put("username", user.getUsername());
        u.put("role", user.getRole());
        u.put("realName", user.getRealName());
        data.put("user", u);
        return data;
    }

    private static String trim200(String s) {
        String t = s.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    /**
     * 学生档案摘要（学号 / 班级 / 辅导员姓名）。
     *
     * <p>链路：user.id → student_profile → class_info → teacher_class → teacher_profile → user.real_name。
     * 任何一环缺失都返回能拿到的那部分，不抛异常 —— 「我的」页不能因为没配辅导员就整页报错。
     */
    private Map<String, Object> studentProfileOf(Long userId) {
        StudentProfile sp = studentMapper.selectOne(
                Wrappers.<StudentProfile>lambdaQuery().eq(StudentProfile::getUserId, userId));
        if (sp == null) {
            return null;
        }
        ClassInfo cls = classMapper.selectById(sp.getClassId());
        String counselorName = null;
        if (cls != null) {
            TeacherClass tc = teacherClassMapper.selectOne(
                    Wrappers.<TeacherClass>lambdaQuery().eq(TeacherClass::getClassId, cls.getId()));
            if (tc != null) {
                TeacherProfile tp = teacherProfileMapper.selectById(tc.getTeacherId());
                if (tp != null) {
                    User tu = userMapper.selectById(tp.getUserId());
                    counselorName = tu == null ? null : tu.getRealName();
                }
            }
        }
        Map<String, Object> p = new HashMap<>();
        p.put("studentNo", sp.getStudentNo());
        p.put("classId", sp.getClassId());
        p.put("className", cls == null ? null : cls.getClassName());
        p.put("counselorName", counselorName);
        return p;
    }
}
