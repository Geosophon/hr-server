import cn.hutool.json.JSONUtil
import com.alibaba.fastjson2.JSONObject
import com.zz.platform.sd.core.model.BusiParam
import com.zz.platform.sd.core.processor.AnylineServiceExt
import groovy.yaml.YamlBuilder
import org.anyline.data.param.init.DefaultConfigStore
import org.anyline.entity.Compare
import org.noear.solon.cloud.CloudClient
import org.slf4j.LoggerFactory
import com.zz.platform.sd.core.processor.RowUtil
/**
 * def db = db as AnylineServiceExt // 业务数据库操作工具
 * def script = script as Map<String, Object> // 当前脚本信息
 * def busiParam = busiParam as BusiParam // 前端传递的参数
 * def datasetConfig = datasetConfig as DatasetIdConfig // 当前 datasestId 的配置
 * def busiConfig = busiConfig as Map<String, Object> // 当前dataset的配置
 * def result = result as Map<String, Map<String, Object>> // 所有步骤的结果
 * def redisTool = redisTool as RedissonClient // redis工具
 * 注意：新增、修改的时候，一定要调用RowUtil.INSTANCE.toDataRow/toDataset方法，否则不会添加保留字段
 */

def script = script as Map
def logger = LoggerFactory.getLogger("${script.modelId}.${script.path}.${script.script}")
def db = db as AnylineServiceExt
def busiParam = busiParam as BusiParam
def rows = busiParam.param.get('model.addFlow')?.rows as List
def row = rows[0]
def nodes = row['nodes'] as Map<String, Object>
def flowId = CloudClient.id().generate()
def serverMap = new HashMap<String, String>()
def config = JSONObject.toJSONString(row)


def nodesList = new ArrayList<>()

nodes.eachWithIndex { String key, Object value, int idx ->
    // todo 实现流程节点的解析
    def flowNodeKey = "flowNode${idx}".toString()
    def flowNodeId = CloudClient.id().generate()
    def server_url = nodes[key]
    serverMap.put(flowNodeKey, server_url)

    def configs = new DefaultConfigStore()
    configs.and(Compare.EQUAL, 'id', key.toLong())
    def mappingRecord = db.query("zz_flow_model", configs)
    def input_param = mappingRecord.get('input_param')
    def output_param = mappingRecord.get('output_param')
    def model_sign = mappingRecord.get('model_sign')

    nodesList.add(flowNodeKey)
    db.insert("zz_flow_node", [
            'id'                : flowNodeId,
            'flow_id'           : flowId,
            'solon_flow_step_id': flowNodeKey,
            'node_type'         : "middle",
            "input_params"      : JSONUtil.toJsonStr(input_param),
            "output_params"     : JSONUtil.toJsonStr(output_param),
            "sign"              : model_sign,
            "node_code"         : key
    ])
}

// todo 流程表解析

def flow_name = row['flowName']
def flow_code = row['flowCode']
def description = row['description']
def solon_config = generateFlowYaml(flow_code, flow_name, nodesList)
def version = 1
def query = db.query("select * from zz_flow where flow_code='${flow_code}' order by flow_version desc limit 1")
if (query != null) {
    version = query.get('flow_version') as int + 1
}
def flowRow = [
        'id':flowId,
        'flow_name': flow_name,
        'flow_code' : flow_code,
        'flow_version' : version,
        'description':description,
        'solon_flow_config':solon_config,
        "node_servers": JSONUtil.toJsonStr(serverMap),
        "configs":config
]
def flow = RowUtil.INSTANCE.toIncreaseDataRow(flowRow, [] as List)
db.insert("zz_flow", flow)

//解析关系映射
def edges = row['edges'] as Map<String, Object>
edges.each { String edgeKey, List<Object> relations ->
    def (sourceNodeId, targetNodeId) = edgeKey.split('_')
    relations.each { relation ->
        def outputParam = relation.get('output', '')
        def inputParam = relation.get('input', '')
        // todo 后续完善其他字段
        db.insert("zz_flow_param_mapping", [
                'id'              : CloudClient.id().generate(),
                'flow_id'         : flowId,
                'source_node_id'  : sourceNodeId,
                'target_node_id'  : targetNodeId,
                'source_param_key': outputParam,
                'target_param_key': inputParam
        ])

    }
}

def generateFlowYaml(String flowId, String title, List<String> middleNodeIds) {
    def yamlBuilder = new YamlBuilder()

    def layout = [
            [id: "start",task: "@startHandler"],
            *middleNodeIds.collect { [id: it, task: "@FlowNodeHandler"] },
            [id: "end",task: "@endHandler"]
    ]

    yamlBuilder(
            id: flowId,
            title: title,
            layout: layout
    )

    return yamlBuilder.toString()
}
