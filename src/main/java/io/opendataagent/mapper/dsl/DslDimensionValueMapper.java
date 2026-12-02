package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslDimensionValue;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DslDimensionValueMapper {
    List<DslDimensionValue> selectByDimensionCode(String dimensionCode);
    List<DslDimensionValue> selectByDimensionCodes(List<String> dimensionCodes);
    List<DslDimensionValue> selectWithNullEmbedding();
    void updateEmbedding(@Param("id") Integer id, @Param("vector") String vector);
}
