package com.bayer.ai.aidashboard.service;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import java.util.*;
import java.util.regex.*;
@Service @RequiredArgsConstructor public class SqlAnalyticsSemanticValidator {
    private final AnalyticalPlanningService planningService;
    public ValidationResult validate(String connectionId, AnalyticalPlan plan, String sql) { return validate(plan, sql); }
    public ValidationResult validate(String question,String sql){return validate(planningService.plan(question),sql);}
    public ValidationResult validate(AnalyticalPlan plan,String sql){List<String> errors=new ArrayList<>();if(sql==null||sql.isBlank())return ValidationResult.failure("SQL is empty");
        if(plan.needsClarification())return ValidationResult.failure("Analytical plan requires clarification: "+plan.clarificationQuestion());
        try {Statement stmt=CCJSqlParserUtil.parse(sql);if(!(stmt instanceof Select select))return ValidationResult.failure("SELECT required");String text=select.toString().toUpperCase(Locale.ROOT);
            if(plan.plainRanking()&&Pattern.compile("\\bNTILE\\s*\\(").matcher(text).find())errors.add("Unrequested NTILE buckets in plain ranking");
            if(plan.plainRanking()&&!Pattern.compile("\\b(DENSE_RANK|RANK)\\s*\\(").matcher(text).find())errors.add("Plain ranking requires RANK or DENSE_RANK");
            for(var bucket:plan.buckets())if(!Pattern.compile("\\bNTILE\\s*\\(\\s*"+bucket.count()+"\\s*\\)").matcher(text).find())errors.add("Missing NTILE("+bucket.count()+")");
            if(plan.partitioned()&&plan.ranking()&&!text.contains("PARTITION BY"))errors.add("Grouped ranking requires PARTITION BY");
            if(plan.flagAll()&&!Pattern.compile("\\bCASE\\s+WHEN\\b",Pattern.DOTALL).matcher(text).find())errors.add("Flagging requires CASE WHEN");
            PlainSelect main=select.getPlainSelect();if(main!=null&&plan.flagAll()&&main.getWhere()!=null)errors.add("Flag-all query must not filter outer result");
            inspect(select,errors);
            if(plan.ranking()&&!plan.rankings().isEmpty()){
                // Conservative authorization: reject ranking order expressions referencing unrelated source metrics.
                Set<String> allowed=new HashSet<>();for(var r:plan.rankings())allowed.add(r.measure().substring(r.measure().lastIndexOf('.')+1).toUpperCase(Locale.ROOT));
                Matcher m=Pattern.compile("(?i)\\b(?:DENSE_RANK|RANK|NTILE)\\s*\\([^)]*\\)\\s*OVER\\s*\\([^)]*ORDER BY\\s+([A-Za-z_][A-Za-z_0-9.]*)").matcher(text);
                while(m.find()){String col=m.group(1).substring(m.group(1).lastIndexOf('.')+1).toUpperCase(Locale.ROOT);if(!allowed.contains(col)&&!col.startsWith("TOTAL_"))errors.add("Ranking order measure not authorized by analytical plan: "+col);}
            }
        }catch(Exception e){errors.add("SQL semantic parsing failed: "+e.getMessage());}
        return errors.isEmpty()?ValidationResult.success():ValidationResult.failure(new ArrayList<>(new LinkedHashSet<>(errors)));}
    private void inspect(Select s,List<String> errors){if(s.getWithItemsList()!=null)for(WithItem w:s.getWithItemsList())if(w.getSelect()!=null)inspect(w.getSelect(),errors);PlainSelect p=s.getPlainSelect();if(p==null)return;
        check(p.getWhere(),"WHERE",errors);check(p.getHaving(),"HAVING",errors);if(p.getJoins()!=null)for(Join j:p.getJoins())if(j.getOnExpressions()!=null)for(var e:j.getOnExpressions())check(e,"JOIN ON",errors);
    }
    private void check(net.sf.jsqlparser.expression.Expression e,String clause,List<String> errors){if(e!=null&&Pattern.compile("(?i)\\bOVER\\s*\\(").matcher(e.toString()).find())errors.add("Window function not allowed in "+clause);}
}
