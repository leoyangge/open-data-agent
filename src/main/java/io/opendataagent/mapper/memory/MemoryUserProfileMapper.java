package io.opendataagent.mapper.memory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

/**
 * 用户画像 Mapper。
 */
public interface MemoryUserProfileMapper extends BaseMapper<MemoryUserProfile> {

    /**
     * 按 userId 查询用户画像（显式 XML PG SQL）。
     */
    MemoryUserProfile selectByUserId(@Param("userId") String userId);

    /**
     * 按 userId 删除用户画像（显式 XML PG SQL）。
     */
    int deleteByUserId(@Param("userId") String userId);

    /**
     * 覆盖式写入用户画像（user_id 冲突则更新）。
     */
    @Insert("""
            INSERT INTO memory_user_profile (user_id, profile_json, summary_seen, updated_at)
            VALUES (#{userId}, #{profileJson}, #{summarySeen}, now())
            ON CONFLICT (user_id) DO UPDATE SET
                profile_json = EXCLUDED.profile_json,
                summary_seen = EXCLUDED.summary_seen, updated_at = now()
            """)
    int upsert(MemoryUserProfile profile);
}
