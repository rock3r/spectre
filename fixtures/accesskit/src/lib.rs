use accesskit::{
    Action, ActionData, ActionRequest, Node, NodeId, Rect, Role, TreeId, TreeInfo, TreeUpdate,
};

pub const ROOT_ID: NodeId = NodeId(0);
pub const POPOVER_TRIGGER_ID: NodeId = NodeId(12);
pub const POPOVER_ID: NodeId = NodeId(14);

const BUTTON_ID: NodeId = NodeId(1);
const CHECKBOX_ID: NodeId = NodeId(2);
const TEXT_ID: NodeId = NodeId(3);
const GROUP_A_ID: NodeId = NodeId(4);
const GROUP_B_ID: NodeId = NodeId(5);
const DISABLED_ID: NodeId = NodeId(11);
const OFFSCREEN_ID: NodeId = NodeId(13);
const SLIDER_ID: NodeId = NodeId(16);
const DISCLOSURE_ID: NodeId = NodeId(17);
const PLAN_GROUP_ID: NodeId = NodeId(18);
const FREE_PLAN_ID: NodeId = NodeId(19);
const PRO_PLAN_ID: NodeId = NodeId(20);

const VOLUME_MAX: f64 = 100.0;
const VOLUME_STEP: f64 = 5.0;

/// Everything an accessibility action can change. Tests read each change back from the tree.
#[derive(Clone, Debug, PartialEq)]
pub struct FixtureState {
    popover_open: bool,
    newsletter: bool,
    account_name: String,
    volume: f64,
    advanced_open: bool,
    pro_plan: bool,
    scrolled: bool,
    focus: NodeId,
}

impl Default for FixtureState {
    fn default() -> Self {
        Self {
            popover_open: false,
            newsletter: true,
            account_name: "Ada Lovelace".into(),
            volume: 50.0,
            advanced_open: false,
            pro_plan: false,
            scrolled: false,
            focus: BUTTON_ID,
        }
    }
}

impl FixtureState {
    /// Applies one request. Returns false when the target does not handle it, so nothing changed.
    pub fn apply(&mut self, request: &ActionRequest) -> bool {
        match (request.target_node, request.action, &request.data) {
            (POPOVER_TRIGGER_ID, Action::Click, _) => self.popover_open = !self.popover_open,
            (CHECKBOX_ID, Action::Click, _) => self.newsletter = !self.newsletter,
            (FREE_PLAN_ID, Action::Click, _) => self.pro_plan = false,
            (PRO_PLAN_ID, Action::Click, _) => self.pro_plan = true,
            (TEXT_ID, Action::SetValue, Some(ActionData::Value(value))) => {
                self.account_name = value.to_string();
            }
            (SLIDER_ID, Action::SetValue, Some(ActionData::NumericValue(value))) => {
                self.volume = value.clamp(0.0, VOLUME_MAX);
            }
            (SLIDER_ID, Action::Increment, _) => {
                self.volume = (self.volume + VOLUME_STEP).min(VOLUME_MAX);
            }
            (SLIDER_ID, Action::Decrement, _) => {
                self.volume = (self.volume - VOLUME_STEP).max(0.0);
            }
            (DISCLOSURE_ID, Action::Expand, _) => self.advanced_open = true,
            (DISCLOSURE_ID, Action::Collapse, _) => self.advanced_open = false,
            (DISCLOSURE_ID, Action::Click, _) => self.advanced_open = !self.advanced_open,
            (OFFSCREEN_ID, Action::ScrollIntoView, _) => self.scrolled = true,
            (BUTTON_ID | TEXT_ID | SLIDER_ID, Action::Focus, _) => {
                self.focus = request.target_node;
            }
            _ => return false,
        }
        true
    }
}

fn node(role: Role, id: &str, label: &str, bounds: Rect) -> Node {
    let mut node = Node::new(role);
    // Native identifiers are backed by author_id; html_id is retained for AXDOMIdentifier and
    // backends that expose the HTML-shaped attribute.
    node.set_author_id(id);
    node.set_html_id(id);
    node.set_label(label);
    node.set_bounds(bounds);
    node
}

fn rect(y: f64) -> Rect {
    Rect {
        x0: 20.0,
        y0: y,
        x1: 300.0,
        y1: y + 36.0,
    }
}

fn right_rect(y: f64) -> Rect {
    Rect {
        x0: 320.0,
        x1: 600.0,
        ..rect(y)
    }
}

/// Returns the complete deterministic tree consumed by each native-reader integration test.
/// NodeIds are implementation details; `html_id` intentionally contains duplicate platform IDs.
pub fn tree(state: &FixtureState) -> TreeUpdate {
    let mut root = node(
        Role::Window,
        "fixture-window",
        "Spectre AccessKit Fixture",
        Rect {
            x0: 0.0,
            y0: 0.0,
            x1: 640.0,
            y1: 480.0,
        },
    );
    let mut children = vec![
        BUTTON_ID,
        CHECKBOX_ID,
        TEXT_ID,
        GROUP_A_ID,
        GROUP_B_ID,
        DISABLED_ID,
        POPOVER_TRIGGER_ID,
        OFFSCREEN_ID,
        SLIDER_ID,
        DISCLOSURE_ID,
        PLAN_GROUP_ID,
    ];
    if state.popover_open {
        children.push(POPOVER_ID);
    }
    root.set_children(children);

    let mut button = node(Role::Button, "primary-button", "Save changes", rect(20.0));
    button.add_action(Action::Click);
    button.add_action(Action::Focus);
    let mut checkbox = node(Role::CheckBox, "newsletter", "Receive updates", rect(70.0));
    checkbox.set_toggled(state.newsletter.into());
    checkbox.add_action(Action::Click);
    let mut text = node(Role::TextInput, "account-name", "Account name", rect(120.0));
    text.set_value(state.account_name.as_str());
    text.add_action(Action::Focus);
    text.add_action(Action::SetValue);

    let mut group_a = node(Role::Group, "group-a", "First group", rect(170.0));
    group_a.set_children(vec![NodeId(6), NodeId(7)]);
    let mut group_b = node(Role::Group, "group-b", "Second group", rect(270.0));
    group_b.set_children(vec![NodeId(8), NodeId(9)]);
    let duplicate_a = node(
        Role::Label,
        "repeated",
        "Repeated in first group",
        rect(210.0),
    );
    let duplicate_b = node(Role::Label, "repeated", "Repeated sibling one", rect(310.0));
    let duplicate_c = node(Role::Label, "repeated", "Repeated sibling two", rect(350.0));
    let mut nested = node(Role::Group, "nested-group", "Nested group", rect(390.0));
    nested.set_children(vec![NodeId(10)]);
    let nested_label = node(Role::Label, "nested-label", "Nested content", rect(430.0));

    let mut disabled = node(
        Role::Button,
        "disabled-button",
        "Unavailable action",
        rect(400.0),
    );
    disabled.set_disabled();
    let mut trigger = node(Role::Button, "popover-trigger", "Open details", rect(440.0));
    trigger.add_action(Action::Click);
    let mut offscreen = node(
        Role::Button,
        "offscreen-button",
        "Scrolled away",
        if state.scrolled {
            right_rect(400.0)
        } else {
            rect(1200.0)
        },
    );
    offscreen.add_action(Action::ScrollIntoView);

    let mut slider = node(Role::Slider, "volume", "Volume", right_rect(240.0));
    slider.set_numeric_value(state.volume);
    slider.set_min_numeric_value(0.0);
    slider.set_max_numeric_value(VOLUME_MAX);
    slider.set_numeric_value_step(VOLUME_STEP);
    for action in [
        Action::Focus,
        Action::SetValue,
        Action::Increment,
        Action::Decrement,
    ] {
        slider.add_action(action);
    }
    let mut disclosure = node(
        Role::DisclosureTriangle,
        "advanced",
        "Advanced settings",
        right_rect(280.0),
    );
    disclosure.set_expanded(state.advanced_open);
    for action in [Action::Click, Action::Expand, Action::Collapse] {
        disclosure.add_action(action);
    }
    let mut plans = node(
        Role::RadioGroup,
        "plan",
        "Plan",
        Rect {
            x0: 320.0,
            y0: 320.0,
            x1: 600.0,
            y1: 396.0,
        },
    );
    plans.set_children(vec![FREE_PLAN_ID, PRO_PLAN_ID]);
    let mut free_plan = node(
        Role::RadioButton,
        "plan-free",
        "Free plan",
        right_rect(320.0),
    );
    free_plan.set_toggled((!state.pro_plan).into());
    free_plan.add_action(Action::Click);
    let mut pro_plan = node(Role::RadioButton, "plan-pro", "Pro plan", right_rect(360.0));
    pro_plan.set_toggled(state.pro_plan.into());
    pro_plan.add_action(Action::Click);

    let mut nodes = vec![
        (ROOT_ID, root),
        (BUTTON_ID, button),
        (CHECKBOX_ID, checkbox),
        (TEXT_ID, text),
        (GROUP_A_ID, group_a),
        (GROUP_B_ID, group_b),
        (NodeId(6), duplicate_a),
        (NodeId(7), nested),
        (NodeId(8), duplicate_b),
        (NodeId(9), duplicate_c),
        (NodeId(10), nested_label),
        (DISABLED_ID, disabled),
        (POPOVER_TRIGGER_ID, trigger),
        (OFFSCREEN_ID, offscreen),
        (SLIDER_ID, slider),
        (DISCLOSURE_ID, disclosure),
        (PLAN_GROUP_ID, plans),
        (FREE_PLAN_ID, free_plan),
        (PRO_PLAN_ID, pro_plan),
    ];
    if state.popover_open {
        let mut popover = node(
            Role::Dialog,
            "details-popover",
            "Details",
            Rect {
                x0: 320.0,
                y0: 100.0,
                x1: 600.0,
                y1: 220.0,
            },
        );
        popover.set_children(vec![NodeId(15)]);
        nodes.push((POPOVER_ID, popover));
        nodes.push((
            NodeId(15),
            node(
                Role::Label,
                "popover-content",
                "Overlay content",
                rect(140.0),
            ),
        ));
    }
    TreeUpdate {
        nodes,
        tree: Some(TreeInfo::new(ROOT_ID)),
        tree_id: TreeId::ROOT,
        focus: state.focus,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use accesskit::Toggled;

    #[test]
    fn fixed_tree_covers_reader_edge_cases() {
        let update = tree(&FixtureState::default());
        assert_eq!(update.nodes.len(), 19);
        let repeated = update
            .nodes
            .iter()
            .filter(|(_, node)| node.html_id() == Some("repeated"))
            .count();
        assert_eq!(
            repeated, 3,
            "duplicate IDs cover siblings and different parents"
        );
        assert!(update
            .nodes
            .iter()
            .all(|(_, node)| node.author_id() == node.html_id()));
        assert!(update
            .nodes
            .iter()
            .any(|(_, node)| node.value() == Some("Ada Lovelace")));
        assert!(update
            .nodes
            .iter()
            .any(|(_, node)| node.bounds().is_some_and(|bounds| bounds.y0 > 480.0)));
    }

    #[test]
    fn disabled_intent_is_source_level_and_not_inferred_from_actions() {
        let update = tree(&FixtureState::default());
        let find = |id| {
            update
                .nodes
                .iter()
                .find(|(node_id, _)| *node_id == id)
                .map(|(_, node)| node)
                .expect("fixture control must exist")
        };
        let disabled = find(DISABLED_ID);
        let offscreen = find(OFFSCREEN_ID);

        assert_eq!(disabled.author_id(), Some("disabled-button"));
        assert_eq!(disabled.label(), Some("Unavailable action"));
        assert_eq!(disabled.role(), Role::Button);
        assert!(disabled.is_disabled());
        assert_eq!(offscreen.author_id(), Some("offscreen-button"));
        assert_eq!(offscreen.label(), Some("Scrolled away"));
        assert_eq!(offscreen.role(), Role::Button);
        assert!(!offscreen.is_disabled());
        assert!(offscreen.bounds().is_some_and(|bounds| bounds.y0 > 480.0));
    }

    #[test]
    fn duplicate_author_ids_retain_two_distinct_parent_contracts() {
        let update = tree(&FixtureState::default());
        let parents: Vec<_> = update
            .nodes
            .iter()
            .filter(|(_, node)| {
                node.children().iter().any(|child_id| {
                    update
                        .nodes
                        .iter()
                        .any(|(id, child)| id == child_id && child.author_id() == Some("repeated"))
                })
            })
            .map(|(id, _)| *id)
            .collect();
        assert_eq!(parents, vec![GROUP_A_ID, GROUP_B_ID]);
    }

    #[test]
    fn popover_is_added_only_on_demand() {
        let mut state = FixtureState::default();
        assert_eq!(tree(&state).nodes.len(), 19);
        assert!(state.apply(&request(POPOVER_TRIGGER_ID, Action::Click, None)));
        let open = tree(&state);
        assert_eq!(open.nodes.len(), 21);
        assert!(open
            .nodes
            .iter()
            .any(|(id, node)| *id == POPOVER_ID && node.role() == Role::Dialog));
    }

    fn request(target_node: NodeId, action: Action, data: Option<ActionData>) -> ActionRequest {
        ActionRequest {
            action,
            target_tree: TreeId::ROOT,
            target_node,
            data,
        }
    }

    fn after(requests: &[(NodeId, Action, Option<ActionData>)]) -> TreeUpdate {
        let mut state = FixtureState::default();
        for (target, action, data) in requests {
            assert!(state.apply(&request(*target, *action, data.clone())));
        }
        tree(&state)
    }

    fn find(update: &TreeUpdate, id: NodeId) -> &Node {
        &update.nodes.iter().find(|(node, _)| *node == id).unwrap().1
    }

    #[test]
    fn each_action_changes_the_tree_that_readers_see() {
        let toggled = after(&[(CHECKBOX_ID, Action::Click, None)]);
        assert_eq!(find(&toggled, CHECKBOX_ID).toggled(), Some(Toggled::False));

        let text = Some(ActionData::Value("Grace".into()));
        let renamed = after(&[(TEXT_ID, Action::SetValue, text)]);
        assert_eq!(find(&renamed, TEXT_ID).value(), Some("Grace"));

        let louder = after(&[(SLIDER_ID, Action::Increment, None)]);
        assert_eq!(find(&louder, SLIDER_ID).numeric_value(), Some(55.0));
        let too_loud = Some(ActionData::NumericValue(400.0));
        let clamped = after(&[(SLIDER_ID, Action::SetValue, too_loud)]);
        assert_eq!(find(&clamped, SLIDER_ID).numeric_value(), Some(VOLUME_MAX));

        let open = after(&[(DISCLOSURE_ID, Action::Expand, None)]);
        assert_eq!(find(&open, DISCLOSURE_ID).is_expanded(), Some(true));

        let pro = after(&[(PRO_PLAN_ID, Action::Click, None)]);
        assert_eq!(find(&pro, PRO_PLAN_ID).toggled(), Some(Toggled::True));
        assert_eq!(find(&pro, FREE_PLAN_ID).toggled(), Some(Toggled::False));

        let scrolled = after(&[(OFFSCREEN_ID, Action::ScrollIntoView, None)]);
        assert!(find(&scrolled, OFFSCREEN_ID).bounds().unwrap().y1 <= 480.0);

        assert_eq!(after(&[(TEXT_ID, Action::Focus, None)]).focus, TEXT_ID);
    }

    #[test]
    fn unhandled_requests_change_nothing() {
        let mut state = FixtureState::default();
        for (target, action) in [
            (DISABLED_ID, Action::Click),
            (SLIDER_ID, Action::Click),
            (TEXT_ID, Action::SetValue),
        ] {
            assert!(!state.apply(&request(target, action, None)));
        }
        assert_eq!(state, FixtureState::default());
    }
}
