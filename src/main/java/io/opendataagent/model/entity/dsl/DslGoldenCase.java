package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("dsl_golden_case")
public class DslGoldenCase {
    @TableId(type = IdType.AUTO)
    private Integer id;
    private String caseCode;
    private String question;
    private String intent;
    private String dslJson;
    private String description;
    private String source;
    private Boolean isDeleted;
    private String creator;
    private Long createdDt;
    private String lastEditor;
    private Long lastEditedDt;
}
