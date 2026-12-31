package com.basira.sdk.data;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@OrgScoped(publicReadable = true)
@TableName("intel_item")
public class IntelItem {
    @TableId(type = IdType.INPUT)
    public String id;
    public String orgId;
    public String title;

    public IntelItem() {
    }

    public IntelItem(String id, String orgId, String title) {
        this.id = id;
        this.orgId = orgId;
        this.title = title;
    }
}
