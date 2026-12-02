package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DslEntityMapper {
    List<DslEntity> selectAll();
    DslEntity selectByEntityCode(String entityCode);
    List<DslEntity> selectByEntityCodes(List<String> entityCodes);
    List<DslEntity> selectWithNullEmbedding();
    void updateEmbedding(@Param("id") Integer id, @Param("vector") String vector);
}
