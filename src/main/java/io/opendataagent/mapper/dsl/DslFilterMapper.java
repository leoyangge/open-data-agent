package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslFilter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DslFilterMapper {
    List<DslFilter> selectSystemFiltersByEntityCode(String entityCode);
    List<DslFilter> selectRowPermissionFiltersByEntityCode(String entityCode);
    List<DslFilter> selectAllNamedFilters();
    DslFilter selectByFilterCode(String filterCode);
    List<DslFilter> selectByEntityCode(String entityCode);
    List<DslFilter> selectNamedFiltersByVector(@Param("vector") String vector, @Param("limit") int limit);
    List<DslFilter> selectWithNullEmbedding();
    void updateEmbedding(@Param("id") Integer id, @Param("vector") String vector);
}
