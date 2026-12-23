package com.campusleave.service;

import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.domain.entity.LeaveType;
import com.campusleave.domain.mapper.LeaveApplicationMapper;
import com.campusleave.domain.mapper.LeaveTypeMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 请假类型字典服务的单元测试（V1.4）。
 *
 * <p>用 Mockito 隔离 Mapper，覆盖：标签映射 / 只返回 ACTIVE / 停用后不可提交 /
 * 重名拒绝 / 被引用不能删 / 至少保留一个可用类型 / 新类型编码自增。
 */
@ExtendWith(MockitoExtension.class)
class LeaveTypeServiceTest {

    @Mock
    private LeaveTypeMapper leaveTypeMapper;
    @Mock
    private LeaveApplicationMapper applicationMapper;

    private LeaveTypeService service;

    private static LeaveType t(Long id, String code, String name, int sort, String status) {
        LeaveType x = new LeaveType();
        x.setId(id);
        x.setCode(code);
        x.setName(name);
        x.setSortNo(sort);
        x.setStatus(status);
        return x;
    }

    private static List<LeaveType> builtins() {
        return List.of(
                t(1L, "SICK", "病假", 10, "ACTIVE"),
                t(2L, "PERSONAL", "事假", 20, "ACTIVE"),
                t(3L, "OTHER", "其他", 30, "DISABLED"));
    }

    @BeforeEach
    void setUp() {
        service = new LeaveTypeService(leaveTypeMapper, applicationMapper);
        lenient().when(leaveTypeMapper.selectList(any())).thenReturn(builtins());
    }

    @Test
    void labelMapsCodeToName() {
        assertEquals("病假", service.label("SICK"));
        assertEquals("事假", service.label("PERSONAL"));
        // 停用类型的历史展示仍要能翻译
        assertEquals("其他", service.label("OTHER"));
        // 未知编码原样返回，null 当“其他”
        assertEquals("CUSTOM", service.label("CUSTOM"));
        assertEquals("其他", service.label(null));
    }

    @Test
    void activeOptionsSkipsDisabled() {
        List<Map<String, Object>> opts = service.activeOptions();
        assertEquals(2, opts.size());
        assertEquals("SICK", opts.get(0).get("value"));
        assertEquals("病假", opts.get(0).get("label"));
        assertEquals("PERSONAL", opts.get(1).get("value"));
    }

    @Test
    void assertUsableRejectsDisabledOrUnknown() {
        assertDoesNotThrow(() -> service.assertUsable("SICK"));

        BizException disabled = assertThrows(BizException.class, () -> service.assertUsable("OTHER"));
        assertEquals(ErrorCode.BAD_PARAM, disabled.getErrorCode());

        BizException unknown = assertThrows(BizException.class, () -> service.assertUsable("NOPE"));
        assertEquals(ErrorCode.BAD_PARAM, unknown.getErrorCode());
    }

    @Test
    void createRejectsDuplicateName() {
        when(leaveTypeMapper.selectOne(any())).thenReturn(t(1L, "SICK", "病假", 10, "ACTIVE"));
        BizException ex = assertThrows(BizException.class, () -> service.create("病假"));
        assertEquals(ErrorCode.DUPLICATE_SUBMIT, ex.getErrorCode());
        verify(leaveTypeMapper, never()).insert(any(LeaveType.class));
    }

    @Test
    void createRejectsBlankOrTooLongName() {
        assertEquals(ErrorCode.BAD_PARAM,
                assertThrows(BizException.class, () -> service.create("  ")).getErrorCode());
        assertEquals(ErrorCode.BAD_PARAM,
                assertThrows(BizException.class, () -> service.create("一二三四五六七八九十一二三四五六七八九十一")).getErrorCode());
    }

    @Test
    void createGeneratesNextSeriesCode() {
        when(leaveTypeMapper.selectOne(any())).thenReturn(null);
        when(leaveTypeMapper.selectList(any())).thenReturn(List.of(
                t(1L, "SICK", "病假", 10, "ACTIVE"),
                t(4L, "LT02", "公假", 100, "ACTIVE")));
        when(leaveTypeMapper.insert(any(LeaveType.class))).thenAnswer(inv -> {
            LeaveType x = inv.getArgument(0);
            x.setId(9L);
            return 1;
        });

        Map<String, Object> out = service.create("丧假");
        assertEquals(9L, out.get("id"));
        assertEquals("LT03", out.get("code"));
        assertEquals("丧假", out.get("name"));
        verify(leaveTypeMapper, times(1)).insert(any(LeaveType.class));
    }

    @Test
    void renameRejectsDuplicateName() {
        when(leaveTypeMapper.selectById(1L)).thenReturn(t(1L, "SICK", "病假", 10, "ACTIVE"));
        when(leaveTypeMapper.selectOne(any())).thenReturn(t(2L, "PERSONAL", "事假", 20, "ACTIVE"));
        BizException ex = assertThrows(BizException.class, () -> service.rename(1L, "事假"));
        assertEquals(ErrorCode.DUPLICATE_SUBMIT, ex.getErrorCode());
    }

    @Test
    void renameAllowsKeepingOwnName() {
        LeaveType sick = t(1L, "SICK", "病假", 10, "ACTIVE");
        when(leaveTypeMapper.selectById(1L)).thenReturn(sick);
        when(leaveTypeMapper.selectOne(any())).thenReturn(sick);
        assertDoesNotThrow(() -> service.rename(1L, "病假"));
        verify(leaveTypeMapper).updateById(sick);
    }

    @Test
    void cannotDisableLastActiveType() {
        when(leaveTypeMapper.selectList(any())).thenReturn(List.of(
                t(1L, "SICK", "病假", 10, "ACTIVE"),
                t(2L, "PERSONAL", "事假", 20, "DISABLED"),
                t(3L, "OTHER", "其他", 30, "DISABLED")));
        when(leaveTypeMapper.selectById(1L)).thenReturn(t(1L, "SICK", "病假", 10, "ACTIVE"));
        BizException ex = assertThrows(BizException.class, () -> service.setStatus(1L, "DISABLED"));
        assertEquals(ErrorCode.STATUS_CONFLICT, ex.getErrorCode());
    }

    @Test
    void cannotDeleteTypeUsedByApplications() {
        when(leaveTypeMapper.selectById(1L)).thenReturn(t(1L, "SICK", "病假", 10, "ACTIVE"));
        when(applicationMapper.selectCount(any())).thenReturn(3L);
        BizException ex = assertThrows(BizException.class, () -> service.delete(1L));
        assertEquals(ErrorCode.STATUS_CONFLICT, ex.getErrorCode());
        assertTrue(ex.getMessage().contains("停用"), ex.getMessage());
        verify(leaveTypeMapper, never()).deleteById(any(java.io.Serializable.class));
    }

    @Test
    void canDeleteUnusedDisabledType() {
        when(leaveTypeMapper.selectById(3L)).thenReturn(t(3L, "OTHER", "其他", 30, "DISABLED"));
        when(applicationMapper.selectCount(any())).thenReturn(0L);
        assertDoesNotThrow(() -> service.delete(3L));
        verify(leaveTypeMapper).deleteById(3L);
    }
}
