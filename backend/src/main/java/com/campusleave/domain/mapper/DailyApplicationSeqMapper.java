package com.campusleave.domain.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;

/**
 * 按自然日的申请编号计数器（V1.8）。
 *
 * <p>用 MySQL 的 {@code LAST_INSERT_ID(expr)} 在一条原子 UPSERT 里完成
 * 「没有就建 1，有就 +1 并取回新值」：并发提交各自拿到不同序号，
 * 不会像「count(*) + 重试 i」那样在 6 人同刻提交时全部撞号。
 * 必须在同一事务/连接内调用（LAST_INSERT_ID 是连接级变量）。
 */
@Mapper
public interface DailyApplicationSeqMapper {

    @Insert("INSERT INTO daily_application_seq (seq_date, next_val) VALUES (#{day}, LAST_INSERT_ID(1)) "
            + "ON DUPLICATE KEY UPDATE next_val = LAST_INSERT_ID(next_val + 1)")
    int bump(@Param("day") LocalDate day);

    @Select("SELECT LAST_INSERT_ID()")
    Long lastValue();
}
