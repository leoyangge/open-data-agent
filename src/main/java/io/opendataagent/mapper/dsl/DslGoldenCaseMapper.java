package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslGoldenCase;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DslGoldenCaseMapper {
    List<DslGoldenCase> selectAll();
    List<DslGoldenCase> selectVectorSearchRows(@Param("vector") String vector, @Param("limit") int limit);
    List<DslGoldenCase> selectWithNullEmbedding();
    void insertCase(DslGoldenCase goldenCase);
    void updateEmbedding(@Param("id") Integer id, @Param("vector") String vector);
}
