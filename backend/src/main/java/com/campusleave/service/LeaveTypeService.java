package com.campusleave.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.domain.entity.LeaveApplication;
import com.campusleave.domain.entity.LeaveType;
import com.campusleave.domain.mapper.LeaveApplicationMapper;
import com.campusleave.domain.mapper.LeaveTypeMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 请假类型字典（V1.4 leave_type 表）。
 *
 * <p>对应任务书「请假类型统一管理」：管理员可增 / 改名 / 启停 / 删除（未被引用的）。
 * 全系统展示请假类型的地方（字典接口、学生/教师/管理端列表的「病假」这类中文）
 * 统一走这里的 {@link #label(String)}，不再各自写死在代码里。
 *
 * <p><b>缓存</b>：小表，启动懒加载 + 每次写操作后整体刷新（单实例部署；
 * 多实例需要换 Redis 或每次直查，本项目不做）。
 *
 * <p><b>停用 vs 删除</b>：被任何申请引用过的类型不能删（历史记录仍要显示名称），
 * 只能停用；停用后不再出现在字典里，学生端不能选，但历史展示不受影响。
 */
@Service
@RequiredArgsConstructor
public class LeaveTypeService {

    private static final Pattern LT_CODE = Pattern.compile("^LT(\\d+)$");
    private static final String ACTIVE = "ACTIVE";
    private static final String DISABLED = "DISABLED";

    private final LeaveTypeMapper leaveTypeMapper;
    private final LeaveApplicationMapper applicationMapper;

    /** 全部类型快照（按 sort_no, id 排序），null = 尚未加载 */
    private volatile List<LeaveType> cache;

    // ==================== 读 ====================

    /** 全部类型（含停用），按排序号。 */
    public List<LeaveType> all() {
        List<LeaveType> c = cache;
        if (c == null) {
            synchronized (this) {
                c = cache;
                if (c == null) c = reload();
            }
        }
        return c;
    }

    /** 可用类型（ACTIVE），供字典接口输出 {value,label}。 */
    public List<Map<String, Object>> activeOptions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LeaveType t : all()) {
            if (!ACTIVE.equals(t.getStatus())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("value", t.getCode());
            m.put("label", t.getName());
            out.add(m);
        }
        return out;
    }

    /** 类型编码 → 中文名称；未知编码原样返回（兼容极旧数据），null 视为「其他」。 */
    public String label(String code) {
        if (code == null) return "其他";
        for (LeaveType t : all()) {
            if (code.equals(t.getCode())) return t.getName();
        }
        return code;
    }

    public boolean isActive(String code) {
        if (code == null) return false;
        for (LeaveType t : all()) {
            if (code.equals(t.getCode())) return ACTIVE.equals(t.getStatus());
        }
        return false;
    }

    /** 提交申请时调用：类型不存在或已停用一律拒绝。 */
    public void assertUsable(String code) {
        if (!isActive(code)) {
            throw new BizException(ErrorCode.BAD_PARAM, "请假类型不存在或已停用");
        }
    }

    // ==================== 管理端（ADMIN） ====================

    /** 管理端列表：带使用次数（被引用过的类型不能删）。 */
    public List<Map<String, Object>> adminList() {
        Map<String, Long> usage = new HashMap<>();
        for (LeaveApplication a : applicationMapper.selectList(
                Wrappers.<LeaveApplication>lambdaQuery().select(LeaveApplication::getLeaveType))) {
            usage.merge(a.getLeaveType() == null ? "" : a.getLeaveType(), 1L, Long::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (LeaveType t : all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("code", t.getCode());
            m.put("name", t.getName());
            m.put("sortNo", t.getSortNo());
            m.put("status", t.getStatus());
            m.put("usageCount", usage.getOrDefault(t.getCode(), 0L));
            out.add(m);
        }
        return out;
    }

    /** 新建：管理员只填名称，编码自动生成（LT01、LT02 …）。 */
    public Map<String, Object> create(String rawName) {
        String name = normalizeName(rawName);
        assertNameFree(name, null);

        String code = nextCode();
        LeaveType t = new LeaveType();
        t.setCode(code);
        t.setName(name);
        t.setSortNo(100);
        t.setStatus(ACTIVE);
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        try {
            leaveTypeMapper.insert(t);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 并发下编码/名称撞唯一索引
            throw new BizException(ErrorCode.DUPLICATE_SUBMIT, "请假类型已存在，请刷新后重试");
        }
        reload();
        return Map.of("id", t.getId(), "code", code, "name", name);
    }

    public void rename(Long id, String rawName) {
        LeaveType t = mustExist(id);
        String name = normalizeName(rawName);
        assertNameFree(name, id);
        t.setName(name);
        t.setUpdatedAt(LocalDateTime.now());
        try {
            leaveTypeMapper.updateById(t);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new BizException(ErrorCode.DUPLICATE_SUBMIT, "请假类型名称已存在");
        }
        reload();
    }

    public void setStatus(Long id, String status) {
        LeaveType t = mustExist(id);
        if (!ACTIVE.equals(status) && !DISABLED.equals(status)) {
            throw new BizException(ErrorCode.BAD_PARAM, "status 只能是 ACTIVE 或 DISABLED");
        }
        if (DISABLED.equals(status) && ACTIVE.equals(t.getStatus()) && countActive() <= 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "至少保留一个可用的请假类型");
        }
        t.setStatus(status);
        t.setUpdatedAt(LocalDateTime.now());
        leaveTypeMapper.updateById(t);
        reload();
    }

    /** 删除：仅限从未被任何申请引用过的类型；有引用请停用。 */
    public void delete(Long id) {
        LeaveType t = mustExist(id);
        long used = applicationMapper.selectCount(
                Wrappers.<LeaveApplication>lambdaQuery().eq(LeaveApplication::getLeaveType, t.getCode()));
        if (used > 0) {
            throw new BizException(ErrorCode.STATUS_CONFLICT,
                    "已有 " + used + " 条申请使用「" + t.getName() + "」，不能删除；可改为停用");
        }
        if (ACTIVE.equals(t.getStatus()) && countActive() <= 1) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "至少保留一个可用的请假类型");
        }
        leaveTypeMapper.deleteById(id);
        reload();
    }

    // ==================== 内部 ====================

    private synchronized List<LeaveType> reload() {
        List<LeaveType> list = leaveTypeMapper.selectList(
                Wrappers.<LeaveType>lambdaQuery()
                        .orderByAsc(LeaveType::getSortNo)
                        .orderByAsc(LeaveType::getId));
        cache = List.copyOf(list);
        return cache;
    }

    private LeaveType mustExist(Long id) {
        LeaveType t = leaveTypeMapper.selectById(id);
        if (t == null) throw new BizException(ErrorCode.NOT_FOUND, "请假类型不存在");
        return t;
    }

    private String normalizeName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) throw new BizException(ErrorCode.BAD_PARAM, "类型名称不能为空");
        if (name.length() > 20) throw new BizException(ErrorCode.BAD_PARAM, "类型名称不超过 20 个字");
        return name;
    }

    private void assertNameFree(String name, Long exceptId) {
        LeaveType dup = leaveTypeMapper.selectOne(
                Wrappers.<LeaveType>lambdaQuery().eq(LeaveType::getName, name).last("LIMIT 1"));
        if (dup != null && !Objects.equals(dup.getId(), exceptId)) {
            throw new BizException(ErrorCode.DUPLICATE_SUBMIT, "请假类型「" + name + "」已存在");
        }
    }

    private long countActive() {
        return all().stream().filter(t -> ACTIVE.equals(t.getStatus())).count();
    }

    private String nextCode() {
        int max = 0;
        for (LeaveType t : leaveTypeMapper.selectList(null)) {
            Matcher m = LT_CODE.matcher(t.getCode() == null ? "" : t.getCode());
            if (m.matches()) {
                try {
                    max = Math.max(max, Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                    // 溢出的历史编码不参与递增
                }
            }
        }
        return String.format("LT%02d", max + 1);
    }
}
