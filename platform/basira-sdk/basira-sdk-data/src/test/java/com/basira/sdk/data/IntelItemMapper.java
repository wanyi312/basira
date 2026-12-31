package com.basira.sdk.data;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface IntelItemMapper extends BaseMapper<IntelItem> {

    @Select("SELECT id FROM intel_item ORDER BY id")
    List<String> allIds();

    /** 绕过拦截器，只剩行级安全兜底。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id FROM intel_item ORDER BY id")
    List<String> allIdsWithoutInterceptor();

    @InterceptorIgnore(tenantLine = "true")
    @Insert("INSERT INTO intel_item (id, org_id, title) VALUES (#{id}, #{org}, 'x')")
    int insertWithoutInterceptor(@org.apache.ibatis.annotations.Param("id") String id,
                                 @org.apache.ibatis.annotations.Param("org") String org);

    @Insert("INSERT INTO intel_item (id, org_id, title) VALUES ('X-1', 'ORG-B', 'sneaky')")
    int insertLiteralOtherOrg();

    @Update("UPDATE intel_item SET org_id = 'ORG-B' WHERE id = 'A-1'")
    int moveToOtherOrg();

    @Select("SELECT n.id FROM private_note n JOIN intel_item i ON i.id = n.item_id ORDER BY n.id")
    List<String> notesJoinItems();

    @Select("SELECT id FROM intel_item WHERE id IN (SELECT item_id FROM private_note) ORDER BY id")
    List<String> itemsWithNotes();
}
