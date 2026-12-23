package com.campusleave.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campusleave.domain.entity.IdempotencyRecord;
import org.apache.ibatis.annotations.Mapper;

/** 幂等请求记录 Mapper（单表 CRUD 够用）。 */
@Mapper
public interface IdempotencyRecordMapper extends BaseMapper<IdempotencyRecord> {
}
