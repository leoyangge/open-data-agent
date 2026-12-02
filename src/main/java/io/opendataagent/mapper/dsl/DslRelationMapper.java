package io.opendataagent.mapper.dsl;

import org.apache.ibatis.annotations.Mapper;
import io.opendataagent.model.entity.dsl.DslRelation;

import java.util.List;

@Mapper
public interface DslRelationMapper {

    List<DslRelation> selectAll();

    List<DslRelation> selectByEntity(String entityCode);
}
