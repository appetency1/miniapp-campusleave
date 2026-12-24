package com.campusleave.admin;

import com.campusleave.common.PageResult;
import com.campusleave.common.PageQuery;
import com.campusleave.common.Result;
import com.campusleave.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 管理端接口（03_API §7，18 个端点）。
 *
 * <p>整个类的门禁只有一条：{@code requireRole("ADMIN")}。
 * 教师账号即使知道 URL 也进不来 —— 管理端能改密码、能停用账号，
 * 权限必须比教师端更硬。
 */
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminService service;

    // ---------------- 7.1 账号 ----------------

    @GetMapping("/users")
    public Result<PageResult<Map<String, Object>>> users(
            @RequestParam(required = false) String role,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.users(role, keyword, PageQuery.clampPage(page), PageQuery.clampSize(size)));
    }

    @PostMapping("/users")
    public Result<Map<String, Object>> createUser(@RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.createUser(body));
    }

    @PutMapping("/users/{id}/status")
    public Result<Void> setStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.setUserStatus(id, body == null ? null : body.get("status"));
        return Result.ok();
    }

    @PutMapping("/users/{id}/password")
    public Result<Void> resetPassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.resetPassword(id, body == null ? null : body.get("newPassword"));
        return Result.ok();
    }

    /**
     * 强制解绑某个账号的微信（03_API §7.5）。
     *
     * <p>学生线下找过来（微信换号、旧手机丢了）时的运维入口；
     * 正常流程走申诉列表，那里有学生填的说明和密码校验痕迹。
     */
    @DeleteMapping("/users/{id}/wx-binding")
    public Result<Void> unbindWx(@PathVariable Long id) {
        CurrentUser.requireRole("ADMIN");
        service.unbindWx(id);
        return Result.ok();
    }

    // ---------------- 7.5 微信解绑申诉 ----------------

    @GetMapping("/wx-appeals")
    public Result<PageResult<Map<String, Object>>> wxAppeals(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.wxAppeals(status,
                PageQuery.clampPage(page), PageQuery.clampSize(size)));
    }

    /** 通过：把该学号改绑到申诉人的新微信（同一事务） */
    @PostMapping("/wx-appeals/{id}/approve")
    public Result<Void> approveWxAppeal(@PathVariable Long id) {
        CurrentUser.requireRole("ADMIN");
        service.approveWxAppeal(id);
        return Result.ok();
    }

    /** 驳回：只改状态，绑定不动 */
    @PostMapping("/wx-appeals/{id}/reject")
    public Result<Void> rejectWxAppeal(@PathVariable Long id, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.rejectWxAppeal(id, body == null ? null : body.get("note"));
        return Result.ok();
    }

    // ---------------- 7.2 班级 ----------------

    @GetMapping("/classes")
    public Result<PageResult<Map<String, Object>>> classes(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.classes(keyword, PageQuery.clampPage(page), PageQuery.clampSize(size)));
    }

    @PostMapping("/classes")
    public Result<Map<String, Object>> createClass(@RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.createClass(body));
    }

    @PutMapping("/classes/{id}")
    public Result<Void> updateClass(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        service.updateClass(id, body);
        return Result.ok();
    }

    @DeleteMapping("/classes/{id}")
    public Result<Void> disableClass(@PathVariable Long id) {
        CurrentUser.requireRole("ADMIN");
        service.disableClass(id);
        return Result.ok();
    }

    // ---------------- 7.3 辅导员-班级绑定 ----------------

    @GetMapping("/teacher-classes")
    public Result<List<Map<String, Object>>> teacherClasses(
            @RequestParam(required = false) Long teacherId,
            @RequestParam(required = false) Long classId) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.teacherClasses(teacherId, classId));
    }

    @PostMapping("/teacher-classes")
    public Result<Map<String, Object>> bind(@RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.bind(body));
    }

    @DeleteMapping("/teacher-classes/{id}")
    public Result<Void> unbind(@PathVariable Long id) {
        CurrentUser.requireRole("ADMIN");
        service.unbind(id);
        return Result.ok();
    }

    /** 原子改派辅导员：同事务内查旧并换成新老师（无旧绑定时直接新建）。 */
    @PostMapping("/classes/{classId}/counselor")
    public Result<Map<String, Object>> assignCounselor(@PathVariable Long classId,
                                                       @RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        Object tid = body == null ? null : body.get("teacherId");
        if (tid == null) throw new com.campusleave.common.BizException(
                com.campusleave.common.ErrorCode.BAD_PARAM, "teacherId 必填");
        return Result.ok(service.assignCounselor(classId, Long.valueOf(String.valueOf(tid))));
    }

    // ---------------- 7.4 系统配置 ----------------

    @GetMapping("/configs")
    public Result<List<Map<String, Object>>> configs() {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.configs());
    }

    @PutMapping("/configs/{key}")
    public Result<Void> updateConfig(@PathVariable String key, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.updateConfig(key, body == null ? null : body.get("configValue"));
        return Result.ok();
    }

    // ---------------- 7.6 管理端概览 ----------------

    @GetMapping("/overview")
    public Result<Map<String, Object>> overview() {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.overview());
    }

    // ---------------- 7.7 全校申请列表 ----------------

    @GetMapping("/applications")
    public Result<PageResult<Map<String, Object>>> applications(
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String review,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean pool,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.applications(scope, review, status, keyword, pool,
                PageQuery.clampPage(page), PageQuery.clampSize(size)));
    }

    // ---- 7.6 管理员代批 / 纠错（V1.9） ----

    @PostMapping("/applications/{id}/approve")
    public Result<Map<String, Object>> approveApplication(@PathVariable Long id,
                                                           @RequestBody(required = false) Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.approveApplication(id, body == null ? null : body.get("comment")));
    }

    @PostMapping("/applications/{id}/reject")
    public Result<Void> rejectApplication(@PathVariable Long id,
                                          @RequestBody(required = false) Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.rejectApplication(id, body == null ? null : body.get("reason"));
        return Result.ok();
    }

    @PostMapping("/applications/{id}/reopen")
    public Result<Void> reopenApplication(@PathVariable Long id,
                                          @RequestBody(required = false) Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.reopenApplication(id, body == null ? null : body.get("reason"));
        return Result.ok();
    }

    @PostMapping("/applications/{id}/close")
    public Result<Void> closeApplication(@PathVariable Long id,
                                         @RequestBody(required = false) Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.closeApplication(id, body == null ? null : body.get("reason"));
        return Result.ok();
    }

    @PostMapping("/applications/{id}/assign")
    public Result<Void> assignApplication(@PathVariable Long id,
                                          @RequestBody Map<String, Object> body) {
        CurrentUser.requireRole("ADMIN");
        Object tid = body == null ? null : body.get("teacherId");
        if (tid == null) throw new com.campusleave.common.BizException(
                com.campusleave.common.ErrorCode.BAD_PARAM, "teacherId 必填");
        service.assignApplication(id, Long.valueOf(String.valueOf(tid)));
        return Result.ok();
    }

    // ---------------- 7.5 全校统计 ----------------

    @GetMapping("/stats")
    public Result<Map<String, Object>> stats(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.stats(startDate, endDate));
    }

    // ---------------- 7.8 请假类型管理（V1.4） ----------------

    @GetMapping("/leave-types")
    public Result<List<Map<String, Object>>> leaveTypes() {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.leaveTypes());
    }

    @PostMapping("/leave-types")
    public Result<Map<String, Object>> createLeaveType(@RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        return Result.ok(service.createLeaveType(body == null ? null : body.get("name")));
    }

    @PutMapping("/leave-types/{id}")
    public Result<Void> renameLeaveType(@PathVariable Long id, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.renameLeaveType(id, body == null ? null : body.get("name"));
        return Result.ok();
    }

    @PutMapping("/leave-types/{id}/status")
    public Result<Void> setLeaveTypeStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        CurrentUser.requireRole("ADMIN");
        service.setLeaveTypeStatus(id, body == null ? null : body.get("status"));
        return Result.ok();
    }

    @DeleteMapping("/leave-types/{id}")
    public Result<Void> deleteLeaveType(@PathVariable Long id) {
        CurrentUser.requireRole("ADMIN");
        service.deleteLeaveType(id);
        return Result.ok();
    }
}
