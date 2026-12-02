package com.campusleave.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campusleave.domain.entity.WxBinding;
import org.apache.ibatis.annotations.Mapper;

/** 微信绑定关系 Mapper（单表 CRUD 够用，无复杂查询）。 */
@Mapper
public interface WxBindingMapper extends BaseMapper<WxBinding> {
}
