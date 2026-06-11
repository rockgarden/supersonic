package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("s2_dict")
public class DictDO {

    @TableId(type = IdType.AUTO)
    private Integer id;

    private String type;

    private String value;

    private String label;

}
