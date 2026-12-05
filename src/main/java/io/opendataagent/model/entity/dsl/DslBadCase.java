package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("dsl_bad_case")
public class DslBadCase {
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PROMOTED = "PROMOTED";
    public static final String STATUS_DISMISSED = "DISMISSED";

    @TableId(type = IdType.AUTO)
    private Long id;
    private String sessionId;
    private String question;
    private String intent;
    private String dslJson;
    private String generatedSql;
    private String failureStage;
    private String failureReason;
    private String status;
    private String correctedDsl;
    private String reviewedBy;
    private OffsetDateTime reviewedAt;
    private OffsetDateTime createdAt;
}
