FROM docker.elastic.co/elasticsearch/elasticsearch:8.17.0
# analysis-pinyin：商品搜索拼音/首字母字段依赖的 ES 分析插件（索引 mapping 使用 pinyin tokenizer）
RUN bin/elasticsearch-plugin install --batch https://get.infini.cloud/elasticsearch/analysis-pinyin/8.17.0
