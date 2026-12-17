package xln.common.expression;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.Data;

import java.util.*;

@Data
public class LogicalOperator implements Element {

    private List<Element> elements = new ArrayList<>();
    private int op = Const.OP_TYPE_AND;

    @JsonCreator
    public LogicalOperator() {
    }

    public LogicalOperator(int op, Element... elems) {
        this.op = op;
        addElements(elems);
    }

    @Override
    public Object eval(Evaluator evaluator) {
        return evaluator.eval(this);
    }

    public void addElements(Element... elems ) {
        elements.addAll(Arrays.asList(elems));
    }
}
