import { registerIslandMounter } from "../runtime/islands";
import {
  mountAssignmentForm,
  mountTemplateBuilder,
} from "../islands/forms-builder/FormsBuilderIsland";

registerIslandMounter("forms-template-builder", mountTemplateBuilder, "[data-df-builder]");
registerIslandMounter("forms-assignment-form", mountAssignmentForm, "[data-df-assignment-form]");
