package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslDataSource;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface DslDataSourceMapper {
    List<DslDataSource> selectAllEnabled();
    DslDataSource selectByCode(String datasourceCode);
}
