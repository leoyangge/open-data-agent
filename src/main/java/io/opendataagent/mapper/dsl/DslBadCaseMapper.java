package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslBadCase;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DslBadCaseMapper {
    void insertBadCase(DslBadCase badCase);
    DslBadCase selectById(@Param("id") Long id);
    List<DslBadCase> selectByStatus(@Param("status") String status, @Param("limit") int limit);
    long countByStatus(@Param("status") String status);
    void updateReviewStatus(DslBadCase badCase);
}
