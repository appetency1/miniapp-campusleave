package com.campusleave.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campusleave.domain.entity.UploadedFile;
import org.apache.ibatis.annotations.Mapper;

/** 上传文件归属登记 Mapper（V1.8）。 */
@Mapper
public interface UploadedFileMapper extends BaseMapper<UploadedFile> {
}
