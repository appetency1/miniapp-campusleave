package com.campusleave.student;

import com.campusleave.domain.entity.LeaveApplication;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计算展示态（01 §4.1）的单元测试：纯函数，不依赖 Spring 上下文。
 *
 * <p>覆盖 8 个枚举值的映射与三个关键边界：
 * now == start（立刻算请假中）、now == end（>= 即逾期）、APPROVED 但已有 actual_end_time（防御性视为已完成）。
 */
class EffectiveStatusTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 24, 8, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 24, 18, 0);

    private LeaveApplication approved() {
        LeaveApplication a = new LeaveApplication();
        a.setStatus("APPROVED");
        a.setStartTime(START);
        a.setEndTime(END);
        return a;
    }

    private LeaveApplication withStatus(String status) {
        LeaveApplication a = new LeaveApplication();
        a.setStatus(status);
        return a;
    }

    @Test
    void nonApprovedStatusesMapDirectly() {
        assertEquals(EffectiveStatus.PENDING, EffectiveStatus.of(withStatus("PENDING"), START));
        assertEquals(EffectiveStatus.REJECTED, EffectiveStatus.of(withStatus("REJECTED"), START));
        assertEquals(EffectiveStatus.WITHDRAWN, EffectiveStatus.of(withStatus("WITHDRAWN"), START));
        assertEquals(EffectiveStatus.CANCELLED, EffectiveStatus.of(withStatus("CANCELLED"), START));
        assertEquals(EffectiveStatus.COMPLETED, EffectiveStatus.of(withStatus("COMPLETED"), START));
    }

    @Test
    void unknownStatusFallsBackToPending() {
        // 兜底：脏数据不应让整页报错
        assertEquals(EffectiveStatus.PENDING, EffectiveStatus.of(withStatus("WHATEVER"), START));
    }

    @Test
    void approvedBeforeStartIsWaitingStart() {
        assertEquals(EffectiveStatus.WAITING_START,
                EffectiveStatus.of(approved(), START.minusSeconds(1)));
    }

    @Test
    void approvedAtExactStartIsInProgress() {
        // now == start_time 已经算请假中（start_time <= now）
        assertEquals(EffectiveStatus.IN_PROGRESS, EffectiveStatus.of(approved(), START));
    }

    @Test
    void approvedInsideWindowIsInProgress() {
        assertEquals(EffectiveStatus.IN_PROGRESS,
                EffectiveStatus.of(approved(), LocalDateTime.of(2026, 12, 24, 12, 0)));
    }

    @Test
    void approvedAtExactEndIsOverdue() {
        // 01 §4.1：now >= end_time 即逾期（>= 不是 >）
        assertEquals(EffectiveStatus.OVERDUE, EffectiveStatus.of(approved(), END));
    }

    @Test
    void approvedAfterEndIsOverdue() {
        assertEquals(EffectiveStatus.OVERDUE, EffectiveStatus.of(approved(), END.plusSeconds(1)));
    }

    @Test
    void approvedWithActualEndTimeIsCompleted() {
        // 防御：正常流程下 status 已同步为 COMPLETED，这里兜住“APPROVED 却已写实际结束时间”的脏数据
        LeaveApplication a = approved();
        a.setActualEndTime(END);
        assertEquals(EffectiveStatus.COMPLETED, EffectiveStatus.of(a, END.minusHours(1)));
    }

    @Test
    void activeAndClosedHelpers() {
        assertTrue(EffectiveStatus.IN_PROGRESS.isActive());
        assertTrue(EffectiveStatus.OVERDUE.isActive());
        assertFalse(EffectiveStatus.PENDING.isActive());
        assertFalse(EffectiveStatus.WAITING_START.isActive());

        assertTrue(EffectiveStatus.COMPLETED.isClosed());
        assertTrue(EffectiveStatus.REJECTED.isClosed());
        assertTrue(EffectiveStatus.WITHDRAWN.isClosed());
        assertTrue(EffectiveStatus.CANCELLED.isClosed());
        assertFalse(EffectiveStatus.IN_PROGRESS.isClosed());
    }
}
