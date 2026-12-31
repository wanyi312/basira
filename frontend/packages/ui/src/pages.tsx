import { Button, Result } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

export function Forbidden() {
  const { t } = useTranslation();
  return <Result status="403" title="403" subTitle={<>{t('page.forbidden')}<br />{t('page.forbiddenNext')}</>} />;
}

export function NotFound() {
  const { t } = useTranslation();
  return (
    <Result
      status="404"
      title="404"
      subTitle={t('page.notFound')}
      extra={
        <Link to="/">
          <Button type="primary">{t('page.home')}</Button>
        </Link>
      }
    />
  );
}
