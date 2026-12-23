import { registerIslandMounter } from "../runtime/islands";
import {
  mountGradebookForm,
  mountGradebookPage,
} from "../islands/gradebook-grid/GradebookGridIsland";

registerIslandMounter("gradebook-page", mountGradebookPage, "[data-gradebook-page]");
registerIslandMounter("gradebook-grid", mountGradebookForm, "[data-gb-grid-form]");
