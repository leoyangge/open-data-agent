package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * DSL业务实体定义表，用于描述自然语言中的业务对象，例如订单、客户、商品
 */
@Data
@TableName("dsl_entity")
public class DslEntity {
    private Integer id;
    private String entityCode;
    private String entityName;
    private String entityType;
    private String datasourceCode;
    private String domainCode;
    private String physicalTable;
    private String primaryKey;
    private String defaultTimeColumn;
    private String description;
    private Boolean isDeleted;
    private String creator;
    private Long createdDt;
    private String lastEditor;
    private Long lastEditedDt;

    public String resolvedDatasourceCode() {
        return (datasourceCode == null || datasourceCode.isBlank()) ? "default" : datasourceCode.trim();
    }

    public String resolvedDomainCode() {
        return (domainCode == null || domainCode.isBlank()) ? "default" : domainCode.trim();
    }
}
