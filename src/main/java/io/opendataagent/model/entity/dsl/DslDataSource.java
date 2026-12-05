package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * Multi-datasource registration for isolated read-only business databases (PostgreSQL / MySQL).
 */
@Data
@TableName("dsl_datasource")
public class DslDataSource {
    private Integer id;
    private String datasourceCode;
    private String datasourceName;
    private String dialect;
    private String jdbcUrl;
    private String username;
    private String password;
    private String driverClassName;
    private Boolean readOnly;
    private Integer maxPoolSize;
    private Integer statementTimeoutMs;
    private Integer maxRows;
    private String description;
    private Boolean isEnabled;
    private Boolean isDeleted;
    private String creator;
    private Long createdDt;
    private String lastEditor;
    private Long lastEditedDt;
}
