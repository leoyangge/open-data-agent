package io.opendataagent.mapper.dsl;

import io.opendataagent.model.entity.dsl.DslMetricAttribute;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface DslMetricAttributeMapper {
    List<DslMetricAttribute> selectByMetricCode(String metricCode);
    List<DslMetricAttribute> selectByMetricCodes(List<String> metricCodes);
}
