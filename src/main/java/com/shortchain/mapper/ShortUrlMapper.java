package com.shortchain.mapper;

import com.shortchain.entity.ShortUrl;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface ShortUrlMapper {

    @Insert("INSERT INTO t_short_url (id, short_code, original_url, sm3_url, status, expire_at, created_at, updated_at) " +
            "VALUES (#{id}, #{shortCode}, #{originalUrl}, #{sm3Url}, #{status}, #{expireAt}, #{createdAt}, #{updatedAt})")
    void insert(ShortUrl entity);

    @Select("SELECT * FROM t_short_url WHERE short_code = #{shortCode}")
    ShortUrl selectByShortCode(@Param("shortCode") String shortCode);

    @Select("SELECT * FROM t_short_url WHERE sm3_url = #{sm3Url}")
    ShortUrl selectBySm3(@Param("sm3Url") String sm3Url);

    /**
     * 禁用短链：status 0 → 1。
     * <p>
     * 带 {@code AND status = 0} 是为了幂等：重复禁用时影响 0 行，
     * 调用方据此区分「本次真的禁用了」和「本来就已经禁用」。
     * <p>
     * 必须一条 UPDATE 完成，不能「先 select 判 status 再 update」——两步之间有并发窗口。
     *
     * @return 影响行数：0 = 不存在或已禁用，1 = 本次禁用成功
     */
    @Update("UPDATE t_short_url SET status = 1, updated_at = NOW() " +
            "WHERE short_code = #{shortCode} AND status = 0")
    int updateStatusToDisabled(@Param("shortCode") String shortCode);


    @Select("SELECT id, short_code FROM t_short_url WHERE id > #{lastId} ORDER BY id ASC LIMIT #{limit}")
    List<ShortUrl> selectBatchAfterId(@Param("lastId") long lastId, @Param("limit") int limit);
}

