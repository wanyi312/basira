-- 上传的文件与本组织已有素材内容相同时，数据服务判为重复（不再处理），记下原素材，告知上传人（评审 Z04）。
ALTER TABLE src_upload ADD COLUMN duplicate_of VARCHAR(40);
