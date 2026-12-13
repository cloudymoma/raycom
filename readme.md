## A Comprehensive Data Platform on GCP

[![Maven Compile](https://github.com/cloudymoma/raycom/actions/workflows/maven-compile.yml/badge.svg?branch=streaming)](https://github.com/cloudymoma/raycom/actions/workflows/maven-compile.yml)

You can use this master branch as a skeleton beam project

master分支可以用来当作一个骨架项目

beam代码理论上可以驱动spark，flink等等流式框架，详情参考[这里](https://beam.apache.org/documentation/runners/capability-matrix/)

### Overall Streaming System Architecture

![](https://raw.githubusercontent.com/cloudymoma/raycom/streaming/miscs/streaming_gcp.png)

### Proposed streaming pipeline

#### IMPORTANT: in the sample code, the full pipeline (`isBasic=false`) assumes the Pub/Sub message is UTF-8 encoded CSV (`event_ts,thread_id,thread_name,seq,dim1,metrics1`), whereas Basic Mode (`isBasic=true`) assumes UTF-8 encoded JSON

pubsub/kafka -> dataflow/flink -> join dimension table -> data processing (realtime calculation + data warehouse ingestion + back files) -> GCS(avro, csv for both data & deadletter) + BigQuery + HBase/Bigtable (realtime analysis) + Elasticsearch

#### Current pipeline DAG
![](https://raw.githubusercontent.com/cloudymoma/raycom/streaming/miscs/pipeline_dag.png)

- Data consumption from message queue (Pubsub / Kafka)
- Raw data *join* dimension table, MySQL & fit in memory
- Windowed data real-time aggregation then ingest into Bigtable / Hbase
- Hot data ingest into Elasticsearch for realtime analysis
- Ingest into data warehouse (BigQuery) for big data analysis
- Data backup into files (Avro + CSV)

#### GCLB (Google Cloud Load Balancer) real time analysis

We have a dedicated [branch](https://github.com/cloudymoma/raycom/tree/gcp-lb-log) for this.

#### Introduce the Basic Mode

Basic mode is a simplified real time data pipeline sample created for Firebase/GA users as a quickstart.

All you need to do is ensure the `isBasic` flag is set to `true` (the default) in the [runtime parameters](https://github.com/cloudymoma/raycom/blob/streaming/makefile#L25).

Once the flag is on, the pipeline is simple as

events data -> Pubsub -> Dataflow -> BigQuery

You can use this [data generator](https://github.com/cloudymoma/gcpplayground#firebasega-sample-messages-to-pubsub) or publish the json data yourself, as long as you follow our predefined [schema](https://github.com/cloudymoma/raycom/blob/streaming/schemas/bq_firebase.json), which is exactly the same as [Firebase/GA native table](https://support.google.com/firebase/answer/7029846). Then the Beam code will take care of the rest. 

I have tested pub/sub data across regions, TW & US, usually the data will be available in BQ within 500ms.

##### When to consider this solution

- Firebase / GA native pipeline may have a delay up to [48 hours](https://firebase.google.com/docs/projects/bigquery-export)
- Very occasional data losses, and it's hard to pinpoint the causation or fix it
- Limited number of messages per day
- Streaming inserts cost: while the pipeline always runs in streaming mode (`--streaming=true`), setting `bqWriteMethod := fileloads` (the default in `makefile`) uses [`BigQueryIO.Write.Method.FILE_LOADS`](https://github.com/cloudymoma/raycom/blob/streaming/src/main/java/bindiego/BindiegoStreaming.java#L1038-L1043) with a 5-minute triggering frequency instead of [`STREAMING_INSERTS`](https://github.com/cloudymoma/raycom/blob/streaming/src/main/java/bindiego/BindiegoStreaming.java#L1055-L1062) (`bqWriteMethod := streaming`). You can also select [`STORAGE_WRITE_API`](https://github.com/cloudymoma/raycom/blob/streaming/src/main/java/bindiego/BindiegoStreaming.java#L1044-L1051) (`bqWriteMethod := storage-write-api`) or [`STORAGE_API_AT_LEAST_ONCE`](https://github.com/cloudymoma/raycom/blob/streaming/src/main/java/bindiego/BindiegoStreaming.java#L1052-L1054) (`bqWriteMethod := storage-api-at-least-once`)

##### Hints

- You do not have to create the BigQuery table in advance. A time partitioned table based on the event timestamp will be auto created if it doesn't exist. 
- Native BigQuery `JSON` columns (`event_props`, `user_props`, `device_props`) are available in [`schemas/bq_firebase_with_desc.json`](schemas/bq_firebase_with_desc.json) while keeping all legacy columns (`event_params`, `user_properties`, `device`) intact for backwards compatibility. Set `bq_firebase_schema := bq_firebase_with_desc.json` in `makefile`, re-run `make gcs_init` to upload the schema to GCS, and run `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` for those 3 `JSON` columns if writing to an existing table.
- There is no impact on business team at all since the data schema are the same as Firebase / GA native tables. They only see their data much more timely
- In case you may want to migrate your old GA schema to Firebase/GA4, please use the tool [here](https://github.com/cloudymoma/gcp-playgroud-public/tree/master/BigQuery/migrate_GA2Firebase_legacy_data)
- [How to get `user_pseudo_id` from the client SDK](https://github.com/cloudymoma/gcp-playgroud-public/blob/master/BigQuery/get_user_pseudo_id/readme.md)
- [Import segments ](https://firebase.google.com/docs/projects/import-segments) back into Firebase for targeting users

#### Quickstart 快速开始

##### Prerequisites

Java dev environment
- JDK 11+
- Maven

##### Dimension table in MySQL 维度表，这里用MySQL，假设可以全部加载到内存以分发到所有worker

项目里提供了初始化脚本 `scripts/dim1.sql` 维表更新的话直接`update`整个管道就可以了，如果维表需要LRU策略保留在内存，目前还没有办法。

You could use [scripts/dim1.sql](scripts/dim1.sql) to init the MySQL if you use [gcpplayground](https://github.com/cloudymoma/gcpplayground) to generate your messages. Also, you could simply use [this init script](https://github.com/bindiego/local_services/tree/develop/mysql) to run a MySQL instance in [Docker](https://github.com/bindiego/local_services/tree/develop/docker). 

##### Bigtable init 初始化Bigtable，可以用HBase代替

You could use `make` to initialize the Bigtable environment. Adjust the parameters in `makefile` accordingly, e.g. cluster name, region etc.

Create Bigtable cluster, run it once. 拉起一个Bigtable集群实例。

`make btcluster`

Setup Bigtable tables, both tall and wide. 这步会建立一个宽表和一个高表分别用来储存实时分析的数据。

`make btinit`

##### Elasticsearch index & kibana index pattern initialization, ES索引和Kibana的index pattern初始化

The minimum requirement here is to create a targeting index in advance or the job will fail. We'd better not let beam/dataflow to do that.

Following steps are **optional** but you may need to plan ahead for best practices, especially for streaming jobs.

- Create an ES [index template](https://www.elastic.co/guide/en/elasticsearch/reference/current/indices-templates.html), so created index will share the same attributes (settings, mappings etc.)
- Create a Kibana index pattern for query those indices
- Create an ES index alias for ingestion, then rollover manually or automatically

You could use the following scripts for above purposes, but remember to modify the `init.sh` accordingly for connection parameters.

跑初始化脚本前需要注意更新下面4个参数，分别是es的访问地址、kibana的访问地址、用户名和密码。

```
es_client=https://k8es.client.bindiego.com
kbn_host=https://k8na.bindiego.com
es_user=elastic
es_pass=<password>
```

Also, you should update `./scripts/elastic/index-raycom-template.json` accordingly to define the index schema and settings.

初始化ES模版的目的是在注入数据的时候可能会根据时间去建立新的索引，这样他们都具备相同的属性了。那么Kibana里也可以通过同一个索引pattern进行查询。请根据需要设置`./scripts/elastic/index-raycom-template.json`来设置索引属性，然后到`./scripts/elastic`目录下运行`./init.sh`来完成初始化。

then run,

```shell
cd scripts/elastic

./init.sh
```

Finally, you may want to ingest data into different indices on a time basis, like hourly, daily or monthly. This could be controlled by using [Index alias](https://www.elastic.co/guide/en/elasticsearch/reference/current/indices-add-alias.html). So your dataflow job can only specify the name of the alias on start. You can use native Index Lifecycle Management (ILM, shown below) or [Curator](https://www.elastic.co/guide/en/elasticsearch/client/curator/current/index.html) to automate this process.

Let's do this manually in the Kibana **Dev Tools** UI

- Create an index for ingestion

```
PUT raycom-dataflow
```

- Create an index alias
```
POST /_aliases
{
  "actions": [
    {
      "add": {
        "index": "raycom-dataflow",
        "alias": "raycom-dataflow-ingest"
      }
    }
  ]
}
```

- (Optional) Later you may want to ingest into a new index without updating the dataflow job, you could do this
```
POST /_aliases
{
  "actions": [
    {
      "remove": {
        "index": "raycom-dataflow",
        "alias": "raycom-dataflow-ingest"
      },
      "add": {
        "index": "raycom-dataflow-new",
        "alias": "raycom-dataflow-ingest"
      }
    }
  ]
}
```

- (Optional) Alternatively, you could setup [index lifecycle](https://www.elastic.co/guide/en/elasticsearch/reference/current/getting-started-index-lifecycle-management.html)

```
PUT _ilm/policy/raycom_policy
{
  "policy": {
    "phases": {
      "hot": {
        "actions": {
          "rollover": {
            "max_size": "20GB",
            "max_docs": 20000000,
            "max_age": "7d"
          }
        }
      },
      "delete": {
        "min_age": "30d",
        "actions": {
          "delete": {}
        }
      }
    }
  }
}
```

You will need to update the index [template](https://github.com/cloudymoma/raycom/blob/streaming/scripts/elastic/index-raycom-template.json)

```
...
"index_patterns": ["raycom*"],                 
"settings": {
  "number_of_shards": 1,
  "number_of_replicas": 1,
  "index.lifecycle.name": "raycom_policy",      
  "index.lifecycle.rollover_alias": "raycom-dataflow-ingest"    
}
...
```

```
PUT raycom-dataflow-000001
{
  "aliases": {
    "raycom-dataflow-ingest": { "is_write_index": true } 
  }
}
```

Other out of scope topics on Elastic best practices,

- [Index Lifecycle Management](https://www.elastic.co/guide/en/elasticsearch/reference/current/index-lifecycle-management.html)
- [Snapshots & Restore](https://www.elastic.co/guide/en/elasticsearch/reference/current/snapshot-restore.html)
- Elastic stack deployment: [Auto scripts](https://github.com/bindiego/local_services/tree/develop/elastic) or **Highly Recommended** [Elastic on k8s/GKE](https://github.com/elasticsearch-cn/elastic-on-gke)

##### Run the pipeline

This branch is focusing on streaming, so the sample subscribes messages from Pubsub. It's easy to switch to KafkaIO in beam. But the quickest way to produce some dummy data then send to Pubsub for fun is by using [this](https://github.com/cloudymoma/gcpplayground) project.

If you use the [GCP Play Ground](https://github.com/cloudymoma/gcpplayground) to produce the pubsub message, there isn't much to do. Simply update the parameters in `makefile` and make sure you have the corresponding permissions to manipulate the GCP resources.

- **Basic Mode (default in `makefile`):** `isBasic := true` and `bq_firebase_schema := bq_firebase.json` are set by default.
- **Full Pipeline Mode:** To run the full DAG (MySQL lookup + Bigtable + Elasticsearch + GCS CSV/Avro + BigQuery), update `makefile`:
  1. Set `isBasic := false`
  2. Set `bq_firebase_schema := dingoactions.json` (so `make gcs_init` uploads `schemas/dingoactions.json` and `--bqSchema` points to it)
  3. Update `--bqOutputTable` in the `run_dataflow` block (e.g. `$(gcp_project):raycom.dingoactions`) and `pubsub_topic` / `pubsub_sub` to a topic carrying CSV messages
- **Elasticsearch options (`--es*`):** Configured in `makefile` via `--esHost` (supports a single URL or comma-separated node URLs), `--esUser`, `--esPass`, `--esIndex`, `--esMaxBatchSize`, `--esMaxBatchBytes`, `--esNumThread`, and `--esIsIgnoreInsecureSSL`.

Double check the parameters passed to the job trigger in `makefile`, then:

```
make df
```

###### `makefile` targets

| Target | Description |
| --- | --- |
| `make build` / `make clean` | Compile or clean the Maven project |
| `make pubsub_init` | Create the Pub/Sub topic and subscription |
| `make gcs_init` | Create the GCS bucket and upload the BigQuery and Avro schema files |
| `make bq_init` | Create the `raycom` BigQuery dataset |
| `make btcluster` / `make btinit` | Create the Bigtable instance and initialize `bttall` and `btwide` tables |
| `make btdata` / `make btclear` / `make btrelease` | Read sample rows, delete tables, or delete the Bigtable instance |
| `make df` / `make dfup` | Launch a new Dataflow job or update an existing running job (`--update`) |
| `make drain` / `make cancel` | Drain or cancel the Dataflow job |

##### Caveats

The purpose of this project is only to show you how to quickly run a streaming pipeline in Dataflow and the concepts about windowing, triggers & watermark. Even though the running cluster is elastic, you'd better break this big DAG into smaller pipelines and use Pubsub(or Kafka) as a 'communication bus' for better computing resources utilization and easy/faster recovery. Also, there are ways you could improve the performance, i.e. csv data handling etc. It's not the purpose of this example.

这里的代码示例主要为了说明beam的工作原理（触发器、窗口、水印等等）和一般实时+线下adhoc数据分析的一个大体框架。虽然Dataflow引擎可以动态伸缩，如果其他不能动态伸缩的引擎，就更需要把这个大的DAG拆分成一些小的管道，使用发布/订阅引擎作为数据交换媒介。这样维护起来比较清晰，更能提高计算资源的利用率，还在出错的时候相对快的恢复（暴力重跑啥的）。当然，数据处理的效率还有很多优化空间，大家要根据具体场景去做，因为没有唯一标准答案，也就不在这里下功夫了。

[Triggers explained 触发器解释](https://gist.github.com/bindiego/3814cfbd3b8d47216fe74686b0ae4339)

#### FAQ
1. Do I need to setup the BigQuery table in advance?

A: No. The application will create for you, and append to existing table by default.

2. How to control the permissions?

A: This project is currently relying on the service account specified by the `GOOGLE_APPLICATION_CREDENTIALS` environment variable. Consult [here](https://cloud.google.com/docs/authentication/getting-started) for details.

3. More details for triggers?

A: Hope [this](https://gist.github.com/bindiego/3814cfbd3b8d47216fe74686b0ae4339) example explained triggers well.

4. The DAG is too complicated?

A: You will need to comment out the code blocks in the [job code file](https://github.com/cloudymoma/raycom/blob/streaming/src/main/java/bindiego/BindiegoStreaming.java) to simplify it to get a really quick start. Or *master branch* could be another go :)

5. Elasticsearch index alias cannot guarantee all data in a particular window falls into corresponding index during rotation.

A: This actually doesn't matter since you query multiple indices / index pattern anyway.
