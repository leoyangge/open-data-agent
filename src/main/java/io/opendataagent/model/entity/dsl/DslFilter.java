package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Locale;

/**
 * DSL业务过滤规则定义表：
 * <ul>
 *   <li>{@code SYSTEM}: 实体级默认强制过滤（如 is_deleted = false）</li>
 *   <li>{@code NAMED}: 可语义召回的命名业务口径规则（如「异常工单」）</li>
 *   <li>{@code ROW_PERMISSION}: 支持 {@code :user.<key>} 参数绑定的行级数据权限（RLS）</li>
 * </ul>
 */
@Data
@TableName("dsl_filter")
public class DslFilter {

    public static final String SCOPE_SYSTEM = "SYSTEM";
    public static final String SCOPE_NAMED = "NAMED";
    public static final String SCOPE_ROW_PERMISSION = "ROW_PERMISSION";

    private Integer id;
    private String filterCode;
    private String filterName;
    private String entityCode;
    private String attributeCode;
    private String operatorType;
    private String filterScope;
    private String expression;
    private String description;
    private Boolean isSystem;
    private Boolean isDeleted;
    private String creator;
    private Long createdDt;
    private String lastEditor;
    private Long lastEditedDt;

    public String resolvedScope() {
        if (filterScope != null && !filterScope.isBlank()) {
            return filterScope.trim().toUpperCase(Locale.ROOT);
        }
        return Boolean.TRUE.equals(isSystem) ? SCOPE_SYSTEM : SCOPE_NAMED;
    }

    public boolean isSystemScope() {
        return SCOPE_SYSTEM.equals(resolvedScope()) || Boolean.TRUE.equals(isSystem);
    }

    public boolean isNamedScope() {
        return SCOPE_NAMED.equals(resolvedScope()) && !Boolean.TRUE.equals(isSystem);
    }

    public boolean isRowPermissionScope() {
        return SCOPE_ROW_PERMISSION.equals(resolvedScope());
    }
}
