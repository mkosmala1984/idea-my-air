// Draws ```mermaid and ```chart blocks of an answer; importing this registers both.
import { fenceRenderers } from "../markdown/fences";
import { ChartView } from "./ChartView";
import { DiagramView } from "./DiagramView";

export { closeEnlarged, DarkContext, isEnlarged } from "./DiagramView";

fenceRenderers.chart = ChartView;
fenceRenderers.mermaid = DiagramView;
