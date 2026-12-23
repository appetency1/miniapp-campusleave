package com.campusleave.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campusleave.domain.entity.LeaveType;
import org.apache.ibatis.annotations.Mapper;

/** 请假类型字典 Mapper（单表 CRUD 够用）。 */
@Mapper
public interface LeaveTypeMapper extends BaseMapper<LeaveType> {
}
