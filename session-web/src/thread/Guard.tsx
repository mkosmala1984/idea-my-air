import { Component, type ReactNode } from "react";
import { ActionsContext } from "../actions";

/**
 * Keeps one part of an answer that cannot be drawn from taking the page with it: the plugin hears of the error and the
 * reader sees [source] as it was written. A source that failed is not tried again as it grows.
 */
export class Guard extends Component<{ source: string; children: ReactNode }, { failed: string | null }> {
  static contextType = ActionsContext;
  declare context: React.ContextType<typeof ActionsContext>;
  state = { failed: null as string | null };

  static getDerivedStateFromProps(props: { source: string }, state: { failed: string | null }) {
    return state.failed !== null && !props.source.startsWith(state.failed) ? { failed: null } : null;
  }

  componentDidCatch(error: unknown) {
    this.context?.report(error);
    this.setState({ failed: this.props.source });
  }

  render() {
    return this.state.failed === null ? this.props.children : <pre className="undrawn" title="This part could not be drawn">{this.props.source}</pre>;
  }
}
