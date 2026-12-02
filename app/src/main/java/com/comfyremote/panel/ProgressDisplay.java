package com.comfyremote.panel;

import org.json.JSONObject;
import java.util.Iterator;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;

/** Percentages belong to the scope measured by the server, never an invented task timeline. */
final class ProgressDisplay {
    static final class ViewState {
        final String label; final int percent; final boolean indeterminate;
        ViewState(String label, int percent, boolean indeterminate) { this.label=label;this.percent=percent;this.indeterminate=indeterminate; }
    }
    static ViewState forJob(JobRecord job) {
        if (JobRecord.COMPLETED.equals(job.status)) return new ViewState("任务已完成 · 100%",100,false);
        String node=job.currentNode==null||job.currentNode.isEmpty()?"":" · 节点 "+job.currentNode;
        if (JobRecord.FAILED.equals(job.status)) return new ViewState("任务执行失败"+node,0,false);
        if (JobRecord.CANCELLED.equals(job.status)) return new ViewState("任务已取消"+node,0,false);
        if (JobRecord.QUEUED.equals(job.status)) return new ViewState("正在电脑端排队，尚未开始执行",0,true);
        if (JobRecord.LOCAL_QUEUED.equals(job.status)) return new ViewState("等待手机提交",0,true);
        if (JobRecord.SUBMITTING.equals(job.status)) return new ViewState("正在准备或提交任务",0,true);
        if (JobRecord.SUBMISSION_UNKNOWN.equals(job.status)) return new ViewState("提交回执待确认，暂不显示生成百分比",0,true);
        if (JobRecord.SYNCING.equals(job.status)) return new ViewState("执行结束，正在确认和同步结果"+node,0,true);
        boolean measured="node".equals(job.progressScope)&&job.progressMax>0&&Double.isFinite(job.progressValue)&&Double.isFinite(job.progressMax);
        if (!measured) return new ViewState((JobRecord.VERIFYING.equals(job.status)?"状态待确认，等待服务器更新":"正在执行，服务器尚未提供当前节点步数")+node,0,true);
        double percent=Math.max(0,Math.min(100,100*(job.progressValue/job.progressMax)));
        String label=(JobRecord.VERIFYING.equals(job.status)?"末次收到的节点进度":""+(job.progressLabel.isEmpty()?"当前节点进度":job.progressLabel))
                +" "+fraction(job.progressValue)+" / "+fraction(job.progressMax)+" · "+number(percent)+"%"+node;
        if(percent>=100)label+="（节点完成，等待后续执行）";
        return new ViewState(label,(int)Math.round(percent),false);
    }
    private static String number(double value) {
        return value==Math.rint(value)?String.format(Locale.ROOT,"%.0f",value):String.format(Locale.ROOT,"%.1f",value);
    }
    private static String fraction(double value) {
        return java.math.BigDecimal.valueOf(value).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
    static String activeNode(JSONObject nodes, String current) {
        if (nodes==null) return "";
        Set<String> parents=new HashSet<>();Iterator<String> keys=nodes.keys();
        while(keys.hasNext()){JSONObject n=nodes.optJSONObject(keys.next());if(n!=null&&"running".equals(n.optString("state")))parents.add(n.optString("parent_node_id",""));}
        JSONObject preferred=nodes.optJSONObject(current==null?"":current);
        if(preferred!=null&&"running".equals(preferred.optString("state"))&&!parents.contains(current))return current;
        String chosen="";keys=nodes.keys();
        while(keys.hasNext()){String id=keys.next();JSONObject n=nodes.optJSONObject(id);if(n!=null&&"running".equals(n.optString("state"))&&!parents.contains(id))chosen=id;}
        if(!chosen.isEmpty())return chosen;
        return preferred!=null&&"finished".equals(preferred.optString("state"))?current:"";
    }
}
