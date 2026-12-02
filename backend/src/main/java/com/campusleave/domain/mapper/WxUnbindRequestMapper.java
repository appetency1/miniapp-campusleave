package com.campusleave.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campusleave.domain.entity.WxUnbindRequest;
import org.apache.ibatis.annotations.Mapper;

/** 微信解绑申诉 Mapper。 */
@Mapper
public interface WxUnbindRequestMapper extends BaseMapper<WxUnbindRequest> {
}
