package com.basira.sdk.data;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@OrgScoped
@TableName("private_note")
public class PrivateNote {
    @TableId(type = IdType.INPUT)
    public String id;
    public String orgId;
    public String itemId;
    public String body;
}
