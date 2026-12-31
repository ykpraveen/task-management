import { tryParseId, type ApiClients } from '@task-management/api-client';
import { QueryClientProvider, type QueryClient } from '@tanstack/react-query';
import {
  Link,
  Outlet,
  RouterProvider,
  createRootRouteWithContext,
  createRoute,
  createRouter,
  notFound,
  redirect,
  useRouteContext,
  useRouter,
  type RouterHistory,
} from '@tanstack/react-router';
import { useEffect } from 'react';
import { LiveRegionProvider, useAnnouncer } from './a11y/LiveRegion';
import { RouteFocus } from './a11y/RouteFocus';
import { ProfileSettings, TimeZoneOffer } from './auth/ProfileSettings';
import { SignIn } from './auth/SignIn';
import { SIGN_IN_PATH, requireSession, safeRedirectTarget, useCurrentUser, type SessionController } from './auth/session';
import { NotificationBadge, NotificationInbox } from './features/notifications/NotificationInbox';
import { TaskDetails } from './features/tasks/TaskDetails';
import { TaskForm } from './features/tasks/TaskForm';
import { TaskListPage, homeBeforeLoad, validateHomeSearch } from './features/tasks/task-list-route';

/** The query policy (polling, refetch, retries, access-denied clearing) lives with the task feature. */
export { createQueryClient } from './features/tasks/query-policy';

export interface RouterContext {
  queryClient: QueryClient;
  session: SessionController;
  api: ApiClients;
}

/**
 * After any account teardown (sign-out, switch, failed refresh, 401) go to sign-in with a
 * replaced history entry and no search, so the previous account's URL state is not reused.
 */
function SessionTeardownRedirect() {
  const router = useRouter();
  const { session } = useRouteContext({ from: '__root__' });
  const { announce } = useAnnouncer();
  useEffect(
    () =>
      session.onTeardown((reason) => {
        void router.navigate({ to: SIGN_IN_PATH, search: {}, replace: true });
        if (reason === 'sign-out') announce('You are signed out.');
        else if (reason !== 'account-switch') announce('Your session ended. Sign in again.');
      }),
    [router, session, announce],
  );
  return null;
}

function RootLayout() {
  const { session, api } = useRouteContext({ from: '__root__' });
  const user = useCurrentUser(session);
  return (
    <>
      <a className="skip-link" href="#main">
        Skip to main content
      </a>
      <header className="app-header">
        <p className="app-name">Tasks</p>
        {user ? (
          <>
            <nav aria-label="Main">
              <ul>
                <li>
                  <Link to="/" activeProps={{ 'aria-current': 'page' }} activeOptions={{ exact: true }}>
                    My tasks
                  </Link>
                </li>
                <li>
                  <Link to="/tasks/new" activeProps={{ 'aria-current': 'page' }}>
                    New task
                  </Link>
                </li>
                <li>
                  <NotificationBadge key={user.id} api={api} userId={user.id} />
                </li>
                <li>
                  <Link to="/profile" activeProps={{ 'aria-current': 'page' }}>
                    Profile
                  </Link>
                </li>
              </ul>
            </nav>
            <div className="account">
              <span className="account-name">Signed in as {user.displayName ?? user.email}</span>
              <button type="button" onClick={() => void session.signOut()}>
                Sign out
              </button>
            </div>
          </>
        ) : null}
      </header>
      <main id="main" tabIndex={-1}>
        <TimeZoneOffer session={session} />
        <Outlet />
      </main>
      <RouteFocus />
      <SessionTeardownRedirect />
    </>
  );
}

function SignInPage() {
  const { session } = signInRoute.useRouteContext();
  const search = signInRoute.useSearch();
  const router = useRouter();
  return (
    <SignIn
      session={session}
      onSignedIn={() => void router.navigate({ href: safeRedirectTarget(search.redirect), replace: true })}
    />
  );
}

function HomePage() {
  const { api, session, viewerId } = homeRoute.useRouteContext();
  const search = homeRoute.useSearch();
  const navigate = homeRoute.useNavigate();
  return (
    <TaskListPage
      key={viewerId ?? 'signed-out'}
      api={api}
      session={session}
      search={search}
      navigate={(next) => void navigate({ search: next })}
    />
  );
}

function NotFoundPage() {
  return (
    <>
      <h1>Page not found</h1>
      <p>
        The page does not exist or you do not have access to it. <Link to="/">Go to my tasks</Link>
      </p>
    </>
  );
}

const rootRoute = createRootRouteWithContext<RouterContext>()({
  component: RootLayout,
  notFoundComponent: NotFoundPage,
  staticData: { title: undefined },
});

const signInRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: SIGN_IN_PATH,
  // Only the validated return target is accepted; credentials never enter the URL.
  validateSearch: (search: Record<string, unknown>): { redirect?: string } =>
    typeof search.redirect === 'string' ? { redirect: safeRedirectTarget(search.redirect) } : {},
  beforeLoad: ({ context, search }) => {
    if (context.session.isSignedIn()) {
      throw redirect({ href: safeRedirectTarget(search.redirect), replace: true });
    }
  },
  component: SignInPage,
  staticData: { title: 'Sign in' },
});

/** Layout route for every signed-in page. */
const authenticatedRoute = createRoute({
  getParentRoute: () => rootRoute,
  id: 'authenticated',
  beforeLoad: requireSession,
});

const homeRoute = createRoute({
  getParentRoute: () => authenticatedRoute,
  path: '/',
  validateSearch: validateHomeSearch,
  beforeLoad: homeBeforeLoad,
  component: HomePage,
  staticData: { title: 'My tasks' },
});

function NewTaskPage() {
  const { api, session } = newTaskRoute.useRouteContext();
  const router = useRouter();
  return (
    <>
      <h1>New task</h1>
      <TaskForm
        api={api}
        session={session}
        onSaved={(task) => void router.navigate({ to: '/tasks/$taskId', params: { taskId: task.id } })}
      />
    </>
  );
}

const newTaskRoute = createRoute({
  getParentRoute: () => authenticatedRoute,
  path: '/tasks/new',
  component: NewTaskPage,
  staticData: { title: 'New task' },
});

function TaskPage() {
  const { api, session } = taskRoute.useRouteContext();
  const { taskId } = taskRoute.useParams();
  return <TaskDetails key={taskId} api={api} session={session} taskId={taskId} />;
}

const taskRoute = createRoute({
  getParentRoute: () => authenticatedRoute,
  path: '/tasks/$taskId',
  // IDs stay canonical decimal strings; anything else is not a task URL.
  beforeLoad: ({ params }) => {
    if (!tryParseId(params.taskId)) throw notFound();
  },
  component: TaskPage,
  staticData: { title: 'Task details' },
});

function ProfilePage() {
  const { session } = profileRoute.useRouteContext();
  return <ProfileSettings session={session} />;
}

const profileRoute = createRoute({
  getParentRoute: () => authenticatedRoute,
  path: '/profile',
  component: ProfilePage,
  staticData: { title: 'Profile settings' },
});

function NotificationsPage() {
  const { api, session } = notificationsRoute.useRouteContext();
  const user = useCurrentUser(session);
  return <NotificationInbox key={user?.id ?? 'signed-out'} api={api} session={session} />;
}

const notificationsRoute = createRoute({
  getParentRoute: () => authenticatedRoute,
  path: '/notifications',
  component: NotificationsPage,
  staticData: { title: 'Notifications' },
});

const routeTree = rootRoute.addChildren([
  signInRoute,
  authenticatedRoute.addChildren([homeRoute, newTaskRoute, taskRoute, notificationsRoute, profileRoute]),
]);

export interface AppRouterOptions extends RouterContext {
  history?: RouterHistory;
}

export function createAppRouter({ history, ...context }: AppRouterOptions) {
  return createRouter({
    routeTree,
    context,
    ...(history ? { history } : {}),
    defaultNotFoundComponent: NotFoundPage,
    defaultPreload: false,
  });
}

export type AppRouter = ReturnType<typeof createAppRouter>;

declare module '@tanstack/react-router' {
  interface Register {
    router: AppRouter;
  }
  interface StaticDataRouteOption {
    /** Page title for document.title; omitted when a page sets its own with useDocumentTitle. */
    title?: string | undefined;
  }
}

export function App({ queryClient, router }: { queryClient: QueryClient; router: AppRouter }) {
  return (
    <QueryClientProvider client={queryClient}>
      <LiveRegionProvider>
        <RouterProvider router={router} />
      </LiveRegionProvider>
    </QueryClientProvider>
  );
}
