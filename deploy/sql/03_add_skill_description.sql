-- 仅对尚未添加 ai_description 的旧库执行一次，已有技能的描述默认为 NULL。
ALTER TABLE skill_dict
    ADD COLUMN ai_description VARCHAR(500) DEFAULT NULL COMMENT 'AI生成的技能描述，用于增强向量语义检索';
